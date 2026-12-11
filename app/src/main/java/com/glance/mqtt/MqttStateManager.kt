package com.glance.mqtt

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.glance.BuildConfig
import com.glance.battery.BatteryStatus
import com.glance.config.AppConfig
import com.glance.diagnostics.Diagnostics
import com.glance.screen.ScheduleManager
import com.glance.screen.ScheduleWindow
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class MqttReportedState(
    val screenOn: Boolean,
    val brightness: Int,
    val battery: BatteryStatus? = null
)

/**
 * Lifecycle-independent Home Assistant MQTT integration.
 *
 * The foreground kiosk service owns this class. UI and hardware concerns are supplied through
 * [stateProvider] and [commandHandler], so MQTT stays connected while MainActivity is recreated.
 */
class MqttStateManager(
    private val context: Context,
    private val config: AppConfig,
    private val stateProvider: () -> MqttReportedState,
    private val commandHandler: (MqttLightCommand) -> Unit,
    private val keepAliveSettings: MqttKeepAliveSettings = MqttKeepAliveSettings(context),
    /** Test seam; builds the Paho client from the server URI, client ID and ping sender. */
    private val clientFactory: (String, String, AlarmPingSender) -> MqttAsyncClient =
        ::createClient,
    private val journal: (String) -> Unit = { Diagnostics.record(it) },
    /** Test seam; the screen schedule's current window and its next transition. */
    private val scheduleWindow: () -> ScheduleWindow = { ScheduleManager.windowAt(config) },
    /**
     * False in recovery builds, whose panel hides the wake intervals, so nothing could turn the
     * wakeups off there.
     */
    private val wakeAvailable: Boolean = !BuildConfig.RESTORE_BUILD
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val deviceId = config.mqttDeviceId
    private val clientId = "glance_${MqttContract.sanitizeId(deviceId)}"
    private val topics = MqttContract.topics(config.mqttDiscoveryPrefix, deviceId)
    private val serverUri by lazy {
        MqttEndpoint.serverUri(config.mqttBrokerHost, config.mqttBrokerPort)
    }

    private var client: MqttAsyncClient? = null
    private var pingSender: AlarmPingSender? = null
    private var connectOptions: MqttConnectOptions? = null
    @Volatile private var running = false
    @Volatile private var connecting = false
    private var initialReconnectAttempt = 0
    private var cleanupOnly = false
    /**
     * The first connection starts with a clean session: a cleanup is pending, so the broker may
     * still hold a session the old configuration left, with commands queued while MQTT was off.
     */
    private var cleanStart = false
    /** Whether a session was ever up; from then on Paho owns reconnecting. */
    @Volatile private var connectedOnce = false
    private val initialRetry = Runnable { connectWithInitialRetry() }
    /** Orders [stop] clearing [running] with the loss path starting the retry alarm. */
    private val retryAlarmLock = Any()
    /**
     * Retry alarms in a row that found an attempt still running; reset when an attempt ends.
     * After the first connection Paho's own attempts end unseen, so two of them, each caught
     * running by an alarm, can pass for one stuck attempt; with Paho's timer up to 128 s apart
     * and an attempt failing within its 10 s timeout that is rare, and it costs one attempt.
     */
    @Volatile private var alarmsDuringOneAttempt = 0
    /** A wake probe awaits its acknowledgement; main thread only. */
    private var probeInFlight = false
    /**
     * Counts probes, so a late acknowledgement settles only its own. After a forced disconnect
     * Paho sends an unacknowledged QoS 1 publish again on the next connection, and its token can
     * then complete during a later probe.
     */
    private var probeGeneration = 0
    private val probeTimeout = Runnable { abandonUnansweredProbe() }

    /**
     * Backs up both reconnect paths, which stop while the processor sleeps or EMUI freezes
     * Glance with the display off; see [MqttReconnectAlarm].
     */
    private val reconnectAlarm by lazy {
        MqttReconnectAlarm(
            context,
            clientId,
            alarmClockWhileDisplayOff = { keepAliveSettings.alarmClockWhileDisplayOff },
            onRetry = ::retryFromAlarm
        )
    }

    /** Checks the session while the display is off, so a kept command arrives; see [MqttWakeAlarm]. */
    private val wakeAlarm by lazy {
        MqttWakeAlarm(
            context,
            clientId,
            alarmClockWhileDisplayOff = { keepAliveSettings.alarmClockWhileDisplayOff },
            nextDelayMs = ::nextWakeDelayMs,
            onWake = ::wakeFromAlarm
        )
    }

    fun start() {
        if (running) return
        if (config.mqttBrokerHost.isBlank()) {
            Log.w(TAG, "MQTT broker host is empty")
            return
        }

        try {
            val pendingCleanup = config.pendingDiscoveryCleanupTopics(serverUri).isNotEmpty()
            if (!config.mqttEnabled && !pendingCleanup) {
                Log.i(TAG, "MQTT integration disabled")
                return
            }
            cleanupOnly = !config.mqttEnabled
            cleanStart = pendingCleanup
            val alarmPingSender = AlarmPingSender(
                context,
                clientId,
                alarmClockWhileDisplayOff = { keepAliveSettings.alarmClockWhileDisplayOff }
            )
            val mqttClient = clientFactory(serverUri, clientId, alarmPingSender)
            mqttClient.setCallback(createCallback(mqttClient))
            client = mqttClient
            pingSender = alarmPingSender
            connectOptions = buildConnectOptions()
            connectedOnce = false
            alarmsDuringOneAttempt = 0
            probeInFlight = false
            running = true
            // Armed until the first connection, so an attempt that hangs is retried as well.
            reconnectAlarm.start()
            if (!cleanupOnly && wakeAvailable) wakeAlarm.start()
            connectWithInitialRetry()
        } catch (e: Exception) {
            running = false
            Log.e(TAG, "Failed to start MQTT (${failureKind(e)})")
        }
    }

    fun stop() {
        synchronized(retryAlarmLock) { running = false }
        connecting = false
        probeInFlight = false
        mainHandler.removeCallbacksAndMessages(null)

        val mqttClient = client
        val alarmPingSender = pingSender
        client = null
        pingSender = null
        connectOptions = null
        if (mqttClient != null) {
            try {
                if (mqttClient.isConnected) {
                    mqttClient.publish(
                        topics.availability,
                        message("offline", retained = true)
                    ).waitForCompletion(DISCONNECT_TIMEOUT_MS)
                    mqttClient.disconnect(DISCONNECT_TIMEOUT_MS)
                        .waitForCompletion(DISCONNECT_TIMEOUT_MS)
                }
            } catch (e: Exception) {
                Log.w(TAG, "MQTT shutdown did not complete cleanly (${failureKind(e)})")
            } finally {
                try {
                    // A configuration reload can race an asynchronous connect. Forced close is
                    // required here; otherwise the abandoned client keeps reconnecting with the
                    // same client ID and the broker continuously evicts the replacement client.
                    mqttClient.close(true)
                } catch (e: Exception) {
                    Log.w(TAG, "MQTT client could not be closed (${failureKind(e)})")
                }
            }
        }
        // A forced close skips Paho's own teardown, so the keep-alive alarm and its receiver are
        // released here instead of leaking into the next manager instance.
        alarmPingSender?.stop()
        reconnectAlarm.stop()
        wakeAlarm.stop()
        Log.i(TAG, "MQTT manager stopped")
    }

    /**
     * Removes every retained discovery entry before switching prefix/device configuration, and
     * leaves the subscriptions the new configuration no longer uses ([obsoleteSubscriptions]), so
     * the persistent session stops queueing for them. [onComplete] runs once both are settled.
     */
    fun removeDiscovery(onComplete: () -> Unit = {}) {
        val cleanupServerUri = runCatching { serverUri }.getOrNull()
        if (cleanupServerUri == null) {
            mainHandler.post(onComplete)
            return
        }

        val discoveryTopics = topics.discoveryTopics
        val mqttClient = client
        if (mqttClient?.isConnected != true) {
            discoveryTopics.forEach { config.queueDiscoveryCleanup(cleanupServerUri, it) }
            Log.w(TAG, "Discovery cleanup queued until broker reconnects")
            mainHandler.post(onComplete)
            return
        }

        val removed = ConcurrentHashMap.newKeySet<String>()
        val settled = AtomicInteger(0)
        val completed = AtomicBoolean(false)
        lateinit var timeout: Runnable
        val unsubscribe = obsoleteSubscriptions()
        val expected = discoveryTopics.size + if (unsubscribe.isEmpty()) 0 else 1
        val unsubscribed = AtomicBoolean(unsubscribe.isEmpty())
        /**
         * Orders [finish] queueing the session cleanup with a discovery removal confirming late:
         * one that arrives once the removal has finished leaves the queue alone, or it could
         * cancel that cleanup, which shares its topic. A late confirmation only leaves an entry
         * queued that a later connection removes again, which does no harm.
         */
        val queueLock = Any()

        fun finish(): Unit = synchronized(queueLock) {
            if (!completed.compareAndSet(false, true)) return
            mainHandler.removeCallbacks(timeout)
            val outstanding = discoveryTopics.filterNot(removed::contains)
            if (outstanding.isEmpty()) {
                Log.i(TAG, "MQTT discovery removal confirmed")
            } else {
                outstanding.forEach { config.queueDiscoveryCleanup(cleanupServerUri, it) }
                Log.w(TAG, "${outstanding.size} discovery entries queued for retry")
            }
            if (!unsubscribed.get()) {
                // The broker may still hold those subscriptions and queue for them. A queued
                // removal makes the next start connect once with a clean session, which ends the
                // session even with MQTT switched off; removing the entry again does no harm.
                config.queueDiscoveryCleanup(cleanupServerUri, topics.discovery)
                Log.w(TAG, "MQTT session cleanup queued for retry")
            }
            mainHandler.post(onComplete)
        }

        fun settleOne() {
            if (settled.incrementAndGet() == expected) finish()
        }

        fun settle(topic: String, delivered: Boolean) {
            if (delivered) {
                synchronized(queueLock) {
                    if (!completed.get()) {
                        removed.add(topic)
                        config.markDiscoveryCleanupComplete(cleanupServerUri, topic)
                    }
                }
            }
            settleOne()
        }

        timeout = Runnable { finish() }
        mainHandler.postDelayed(timeout, DISCOVERY_CLEANUP_TIMEOUT_MS)

        discoveryTopics.forEach { topic ->
            try {
                mqttClient.publish(
                    topic,
                    message("", retained = true),
                    null,
                    object : IMqttActionListener {
                        override fun onSuccess(asyncActionToken: IMqttToken?) {
                            settle(topic, delivered = true)
                        }

                        override fun onFailure(
                            asyncActionToken: IMqttToken?,
                            exception: Throwable?
                        ) {
                            Log.w(
                                TAG,
                                "MQTT discovery removal failed (${failureKind(exception)})"
                            )
                            settle(topic, delivered = false)
                        }
                    }
                )
            } catch (e: MqttException) {
                Log.w(TAG, "Unable to publish MQTT discovery removal (${failureKind(e)})")
                settle(topic, delivered = false)
            }
        }

        if (unsubscribe.isNotEmpty()) {
            try {
                mqttClient.unsubscribe(
                    unsubscribe.toTypedArray(),
                    null,
                    object : IMqttActionListener {
                        override fun onSuccess(asyncActionToken: IMqttToken?) {
                            Log.i(TAG, "Left ${unsubscribe.size} MQTT subscriptions of the old configuration")
                            unsubscribed.set(true)
                            settleOne()
                        }

                        override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                            Log.w(TAG, "MQTT unsubscribe failed (${failureKind(exception)})")
                            settleOne()
                        }
                    }
                )
            } catch (e: MqttException) {
                Log.w(TAG, "Unable to unsubscribe from MQTT (${failureKind(e)})")
                settleOne()
            }
        }
    }

    /**
     * Subscriptions the persistent session holds that the configuration about to be applied no
     * longer uses: all of them when MQTT is switched off or moves to another broker, the old
     * status topic when the discovery prefix changes. The broker would otherwise keep them and
     * queue messages for them indefinitely. The client ID never changes, as the device ID does not.
     */
    private fun obsoleteSubscriptions(): List<String> {
        val current = listOf(topics.command, topics.homeAssistantStatus)
        val nextServerUri = runCatching {
            MqttEndpoint.serverUri(config.mqttBrokerHost, config.mqttBrokerPort)
        }.getOrNull()
        if (!config.mqttEnabled || nextServerUri != serverUri) return current
        val next = MqttContract.topics(config.mqttDiscoveryPrefix, deviceId)
        return current - setOf(next.command, next.homeAssistantStatus)
    }

    fun publishCurrentState() {
        publishState()
        publishBatteryState()
    }

    /** Starts the initial connect; false while an attempt is already running. */
    private fun connectWithInitialRetry(): Boolean {
        if (!running || client?.isConnected == true) return true
        if (connecting) return false
        val mqttClient = client ?: return true
        val options = connectOptions ?: return true

        connecting = true
        try {
            mqttClient.connect(options, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) {
                    connecting = false
                    initialReconnectAttempt = 0
                }

                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                    connecting = false
                    // The attempt ended, so the next alarm that finds one running found another.
                    alarmsDuringOneAttempt = 0
                    Log.w(TAG, "Initial MQTT connection failed (${failureKind(exception)})")
                    scheduleInitialReconnect()
                }
            })
            Log.i(TAG, "Connecting to MQTT broker")
        } catch (e: Exception) {
            connecting = false
            Log.w(TAG, "MQTT connect attempt failed synchronously (${failureKind(e)})")
            scheduleInitialReconnect()
            // Paho has an attempt of its own running, which the retry alarm must count as one.
            return !(e is MqttException &&
                e.reasonCode == MqttException.REASON_CODE_CONNECT_IN_PROGRESS.toInt())
        }
        return true
    }

    private fun scheduleInitialReconnect() {
        if (!running) return
        val delayMs = MqttReconnectPolicy.delayForAttempt(initialReconnectAttempt)
        initialReconnectAttempt++
        // One pending retry at most: the retry alarm may have started an attempt meanwhile.
        mainHandler.removeCallbacks(initialRetry)
        mainHandler.postDelayed(initialRetry, delayMs)
        Log.i(TAG, "Retrying initial MQTT connection in ${delayMs}ms")
    }

    /** Called from Paho's thread on a loss, which may race [stop]. */
    private fun startRetryAlarm() {
        // Under the lock stop() clears running with, so no alarm starts once stop() has begun;
        // one started before is cancelled by stop() itself. An alarm started after it would
        // outlive this manager and cancel the next one's: both share the client ID, so both
        // install the same PendingIntent.
        synchronized(retryAlarmLock) {
            if (running) reconnectAlarm.start()
        }
    }

    /** Runs on the main thread when the retry alarm fires; the next alarm is already armed. */
    private fun retryFromAlarm() {
        val mqttClient = client
        if (!running || mqttClient == null || mqttClient.isConnected) {
            reconnectAlarm.stop()
            return
        }
        if (startAttempt(mqttClient)) {
            alarmsDuringOneAttempt = 0
            Log.i(TAG, "Retrying the MQTT connection on the retry alarm")
            journal("MQTT retry alarm: reconnecting")
            return
        }
        alarmsDuringOneAttempt++
        if (alarmsDuringOneAttempt < STUCK_ATTEMPT_ALARMS) {
            journal("MQTT retry alarm: attempt in progress")
            return
        }
        // Paho's connect has no deadline for the broker's CONNACK: its connection timeout covers
        // only the socket, and the keep-alive starts once connected. A broker that accepts TCP
        // but never answers, as one still starting can, would hold the attempt forever. Dropping
        // the socket fails the attempt, which also lets Paho's own backoff carry on. It takes up
        // to about a second, until Paho's receiver wakes from its socket read timeout.
        alarmsDuringOneAttempt = 0
        Log.w(TAG, "Abandoning a stuck MQTT connection attempt")
        journal("MQTT retry alarm: abandoning a stuck connection attempt")
        try {
            mqttClient.disconnectForcibly(0L, 0L, false)
        } catch (e: Exception) {
            Log.w(TAG, "MQTT attempt could not be abandoned (${failureKind(e)})")
        }
        connecting = false
        if (startAttempt(mqttClient)) journal("MQTT retry alarm: reconnecting")
    }

    /**
     * Delay to the next wakeup with the display off: the interval set for the screen schedule's
     * current window, or sooner the start of the next window when that one has an interval of its
     * own, so wakeups begin there although the display stayed off across the transition. 0 when
     * neither window asks for wakeups more often than the keep-alive.
     */
    private fun nextWakeDelayMs(): Long {
        val keepAliveMs = keepAliveSeconds(keepAliveSettings.alarmClockWhileDisplayOff) * 1_000L
        fun intervalMs(minutes: Int): Long =
            (minutes * 60_000L).takeIf { it in 1 until keepAliveMs } ?: 0L

        val window = scheduleWindow()
        val on = window.on
        val here = intervalMs(
            if (on) keepAliveSettings.wakeMinutesScheduledOn else keepAliveSettings.wakeMinutesScheduledOff
        )
        val there = intervalMs(
            if (on) keepAliveSettings.wakeMinutesScheduledOff else keepAliveSettings.wakeMinutesScheduledOn
        )
        // The slack lands the wakeup inside the next window rather than on its edge.
        val nextWindow = window.millisUntilNextTransition
            ?.takeIf { there > 0L }
            ?.plus(WINDOW_SLACK_MS)
        return listOfNotNull(here.takeIf { it > 0L }, nextWindow).minOrNull() ?: 0L
    }

    /**
     * Runs on the main thread when the wake alarm fires with the display off. A session that is
     * down reconnects now instead of on the retry alarm's backoff, and the broker hands over the
     * commands it kept in the persistent session. One that looks up is probed: EMUI may have closed
     * its socket while Glance was frozen, and Paho would only notice on the next keep-alive.
     */
    private fun wakeFromAlarm() {
        val mqttClient = client ?: return
        if (!running) return
        if (!mqttClient.isConnected) {
            if (startAttempt(mqttClient)) {
                Log.i(TAG, "Reconnecting to MQTT on the wake alarm")
                journal("MQTT wake: reconnecting")
            }
            return
        }
        probe(mqttClient)
    }

    /**
     * Publishes an empty, unretained message at QoS 1 to [MqttTopics.probe], which nothing reads
     * and Home Assistant does not see, and waits for the broker's acknowledgement.
     * A socket that is gone fails the publish, and Paho reports the loss and reconnects; one that
     * swallows it silently is abandoned after [PROBE_TIMEOUT_MS].
     */
    private fun probe(mqttClient: MqttAsyncClient) {
        if (probeInFlight) return
        probeInFlight = true
        val generation = ++probeGeneration
        mainHandler.postDelayed(probeTimeout, PROBE_TIMEOUT_MS)
        fun settled(answered: Boolean) = mainHandler.post {
            if (generation != probeGeneration || !probeInFlight) return@post
            mainHandler.removeCallbacks(probeTimeout)
            probeInFlight = false
            if (answered) wakeAlarm.settle()
        }
        try {
            mqttClient.publish(
                topics.probe,
                message("", retained = false),
                null,
                object : IMqttActionListener {
                    override fun onSuccess(asyncActionToken: IMqttToken?) {
                        settled(answered = true)
                    }

                    override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                        // A lost connection also reaches connectionLost, which starts the retries.
                        Log.w(TAG, "MQTT wake probe failed (${failureKind(exception)})")
                        journal("MQTT wake: probe failed (${failureKind(exception)})")
                        settled(answered = false)
                    }
                }
            )
        } catch (e: MqttException) {
            Log.w(TAG, "MQTT wake probe could not be sent (${failureKind(e)})")
            mainHandler.removeCallbacks(probeTimeout)
            probeInFlight = false
        }
    }

    /** The broker never acknowledged the probe: drop the socket and connect again. */
    private fun abandonUnansweredProbe() {
        probeInFlight = false
        val mqttClient = client ?: return
        if (!running || !mqttClient.isConnected) return
        Log.w(TAG, "MQTT wake probe unanswered; reconnecting")
        journal("MQTT wake: probe unanswered; reconnecting")
        try {
            mqttClient.disconnectForcibly(0L, 0L, false)
        } catch (e: Exception) {
            Log.w(TAG, "MQTT session could not be dropped (${failureKind(e)})")
        }
        // A forced disconnect counts as the app's own, so neither Paho nor connectionLost retries.
        startRetryAlarm()
        reconnectAfterAbandon(mqttClient, RECONNECT_AFTER_ABANDON_TRIES)
    }

    /**
     * Paho may still be disconnecting just after [MqttAsyncClient.disconnectForcibly], until its
     * receiver wakes from its socket read timeout, and refuses to reconnect meanwhile. Trying again
     * shortly keeps the reconnect inside the wake lock instead of leaving it to the retry alarm.
     */
    private fun reconnectAfterAbandon(mqttClient: MqttAsyncClient, triesLeft: Int) {
        if (!running || client !== mqttClient || mqttClient.isConnected) return
        if (startAttempt(mqttClient) || triesLeft <= 1) return
        mainHandler.postDelayed(
            { reconnectAfterAbandon(mqttClient, triesLeft - 1) },
            RECONNECT_AFTER_ABANDON_DELAY_MS
        )
    }

    /** Starts a connection attempt now; false when one is already running. */
    private fun startAttempt(mqttClient: MqttAsyncClient): Boolean {
        if (!connectedOnce) {
            if (connecting) return false
            mainHandler.removeCallbacks(initialRetry)
            return connectWithInitialRetry()
        }
        return try {
            // Attempts at once and restarts Paho's own backoff, whose timer may have stalled.
            mqttClient.reconnect()
            true
        } catch (e: MqttException) {
            when (e.reasonCode.toShort()) {
                MqttException.REASON_CODE_CONNECT_IN_PROGRESS,
                MqttException.REASON_CODE_CLIENT_DISCONNECTING -> false
                else -> {
                    // Connected meanwhile, or closed by a stop; nothing for the alarm to do.
                    Log.i(TAG, "MQTT reconnect not started (${failureKind(e)})")
                    true
                }
            }
        }
    }

    internal fun buildConnectOptions(): MqttConnectOptions {
        val storedPassword = config.readMqttPassword()
        if (storedPassword.decryptionFailed) {
            Log.e(TAG, "Stored MQTT password cannot be decrypted; credentials must be replaced")
        }
        return MqttConnectOptions().apply {
            // Paho handles reconnects after a previously successful connection. The explicit
            // retry loop above covers failures before the first successful connection. Both run
            // only while the processor is awake; the retry alarm backs them up.
            isAutomaticReconnect = true
            // Without a version Paho follows a failed 3.1.1 attempt with a 3.1 one of its own,
            // unseen by the listener above; the retry alarm could then never tell an attempt
            // still running from a new one. Mosquitto and other current brokers speak 3.1.1.
            mqttVersion = MqttConnectOptions.MQTT_VERSION_3_1_1
            // A persistent session: while Glance is frozen with the display off, the broker keeps
            // the subscriptions and queues the QoS 1 commands Home Assistant sends, and hands them
            // over on the next connection instead of dropping them. The client ID is stable per
            // device. A cleanup-only connection, with MQTT switched off, ends the session instead,
            // and so does the first connection while a cleanup is pending ([cleanStart]).
            isCleanSession = cleanupOnly || cleanStart
            connectionTimeout = 10
            // Read on every connection: a settings save reconnects, so a changed switch applies.
            keepAliveInterval = keepAliveSeconds(keepAliveSettings.alarmClockWhileDisplayOff)
            maxInflight = 20
            if (config.mqttUsername.isNotBlank()) {
                userName = config.mqttUsername
            }
            if (storedPassword.value.isNotBlank()) {
                password = storedPassword.value.toCharArray()
            }
            setWill(
                topics.availability,
                "offline".toByteArray(Charsets.UTF_8),
                QOS,
                true
            )
        }
    }

    private fun createCallback(callbackClient: MqttAsyncClient) = object : MqttCallbackExtended {
        override fun connectComplete(reconnect: Boolean, serverURI: String?) {
            if (!running || client !== callbackClient) {
                Log.i(TAG, "Ignoring connection from a stopped MQTT client")
                runCatching { callbackClient.close(true) }
                return
            }
            connecting = false
            initialReconnectAttempt = 0
            connectedOnce = true
            if (cleanStart && !cleanupOnly) {
                // The stale session is gone; Paho reuses these options for its reconnects, so
                // every later connection is persistent again and resubscribes below.
                cleanStart = false
                connectOptions?.isCleanSession = false
            }
            mainHandler.removeCallbacks(initialRetry)
            // Kept briefly, for the commands the broker hands over right after accepting.
            reconnectAlarm.stop(settle = true)
            alarmsDuringOneAttempt = 0
            // Paho's callback thread; the wake alarm belongs to the main thread.
            if (wakeAvailable && !cleanupOnly) mainHandler.post { if (running) wakeAlarm.settle() }
            Log.i(TAG, "MQTT connected (reconnect=$reconnect)")
            journal(if (reconnect) "MQTT reconnected" else "MQTT connected")
            try {
                callbackClient.subscribe(
                    arrayOf(topics.command, topics.homeAssistantStatus),
                    intArrayOf(QOS, QOS)
                )
                cleanupQueuedDiscovery()
                if (cleanupOnly) {
                    mainHandler.post { stop() }
                    return
                }
                publishDiscovery()
                publish(topics.availability, "online", retained = true)
                publishCurrentState()
            } catch (e: MqttException) {
                Log.e(TAG, "Failed to initialize MQTT subscriptions (${failureKind(e)})")
            }
        }

        override fun connectionLost(cause: Throwable?) {
            connecting = false
            if (running && client === callbackClient) {
                Log.w(TAG, "MQTT connection lost (${failureKind(cause)})")
                journal("MQTT connection lost (${failureKind(cause)})")
                // Paho retries on its own timer; the alarm keeps retrying if that one stalls.
                startRetryAlarm()
            }
        }

        override fun messageArrived(topic: String, message: MqttMessage) {
            if (!running || client !== callbackClient) return
            val payload = message.toString()
            when (topic) {
                topics.command -> handleCommand(payload)
                topics.homeAssistantStatus -> {
                    if (payload.equals("online", ignoreCase = true)) {
                        publishDiscovery()
                        publishCurrentState()
                    }
                }
            }
        }

        override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
    }

    private fun handleCommand(payload: String) {
        try {
            val command = MqttContract.parseCommand(payload)
            mainHandler.post {
                if (running) {
                    commandHandler(command)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Invalid MQTT light command (${failureKind(e)})")
        }
    }

    private fun publishDiscovery() {
        val deviceName = config.mqttDeviceName
        val model = Build.MODEL
        val appVersion = BuildConfig.VERSION_NAME
        publish(
            topics.discovery,
            MqttContract.discoveryPayload(topics, deviceId, deviceName, model, appVersion),
            retained = true
        )
        publish(
            topics.batteryDiscovery,
            MqttContract.batteryDiscoveryPayload(topics, deviceId, deviceName, model, appVersion),
            retained = true
        )
        publish(
            topics.chargingDiscovery,
            MqttContract.chargingDiscoveryPayload(topics, deviceId, deviceName, model, appVersion),
            retained = true
        )
        Log.i(TAG, "MQTT discovery published")
    }

    private fun cleanupQueuedDiscovery() {
        config.pendingDiscoveryCleanupTopics(serverUri).forEach { topic ->
            if (publish(topic, "", retained = true)) {
                config.markDiscoveryCleanupComplete(serverUri, topic)
                Log.i(TAG, "Removed queued MQTT discovery entry")
            }
        }
    }

    private fun publishState() {
        val state = stateProvider()
        publish(
            topics.state,
            MqttContract.statePayload(state.screenOn, state.brightness),
            retained = true
        )
    }

    /** No-op until the first battery reading arrives; the entity stays unknown rather than wrong. */
    fun publishBatteryState() {
        val battery = stateProvider().battery ?: return
        publish(
            topics.batteryState,
            MqttContract.batteryStatePayload(battery.levelPercent, battery.charging),
            retained = true
        )
    }

    private fun publish(topic: String, payload: String, retained: Boolean): Boolean {
        val mqttClient = client
        if (mqttClient?.isConnected != true) return false
        return try {
            mqttClient.publish(topic, message(payload, retained))
            true
        } catch (e: MqttException) {
            Log.w(TAG, "MQTT publish failed (${failureKind(e)})")
            false
        }
    }

    /** Diagnostic classification that never includes endpoints, topics, payloads, or secrets. */
    private fun failureKind(error: Throwable?): String {
        return when (error) {
            is MqttException -> "reason=${error.reasonCode}"
            null -> "unknown"
            else -> error.javaClass.simpleName
        }
    }

    private fun message(payload: String, retained: Boolean): MqttMessage {
        return MqttMessage(payload.toByteArray(Charsets.UTF_8)).apply {
            qos = QOS
            isRetained = retained
        }
    }

    companion object {
        /** Builds the Paho client with the alarm-driven ping sender and a suspend-aware clock. */
        internal fun createClient(
            serverUri: String,
            clientId: String,
            pingSender: AlarmPingSender
        ) = MqttAsyncClient(
            serverUri,
            clientId,
            MemoryPersistence(),
            pingSender,
            null,
            ElapsedRealtimeTimer
        )

        private const val TAG = "MqttStateManager"
        private const val QOS = 1
        // On battery with the screen off, EMUI delivers even exact wakeup alarms only in
        // five-minute batches, so a ping can arrive up to that much late. The broker gives up
        // after 1.5x this window, which must cover the keep-alive plus that delay; at 60 s the
        // session dropped and reconnected every ~92 s all night.
        internal const val KEEP_ALIVE_SECONDS = 900
        internal const val MAX_ALARM_DELAY_SECONDS = 300

        /**
         * With the keep-alive sent as an alarm clock while the display is off; see
         * [MqttKeepAliveSettings]. Alarm clocks arrive on time; the five-minute batch an ordinary
         * alarm can take once the display is on still fits the broker's grace. The longer period
         * halved the kernel memory the test tablet kept overnight.
         */
        internal const val ALARM_CLOCK_KEEP_ALIVE_SECONDS = 1800

        internal fun keepAliveSeconds(alarmClockWhileDisplayOff: Boolean): Int =
            if (alarmClockWhileDisplayOff) ALARM_CLOCK_KEEP_ALIVE_SECONDS else KEEP_ALIVE_SECONDS
        private const val DISCONNECT_TIMEOUT_MS = 1_000L
        /**
         * Two alarms in a row are at least two minutes apart, far longer than an attempt that is
         * getting anywhere takes.
         */
        internal const val STUCK_ATTEMPT_ALARMS = 2
        /** Far longer than a broker on the LAN takes to acknowledge; within the wake lock. */
        internal const val PROBE_TIMEOUT_MS = 10_000L
        internal const val WINDOW_SLACK_MS = 1_000L
        internal const val RECONNECT_AFTER_ABANDON_TRIES = 6
        internal const val RECONNECT_AFTER_ABANDON_DELAY_MS = 500L
        private const val DISCOVERY_CLEANUP_TIMEOUT_MS = 2_000L
    }
}
