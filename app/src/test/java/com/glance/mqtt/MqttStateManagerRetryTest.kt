package com.glance.mqtt

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.glance.config.AppConfig
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class MqttStateManagerRetryTest {

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val shadowAlarmManager: ShadowAlarmManager get() = shadowOf(alarmManager)
    private val journal = mutableListOf<String>()
    private lateinit var fake: FakeClient
    private lateinit var manager: MqttStateManager
    private lateinit var config: AppConfig
    private val keepAliveSettings by lazy { MqttKeepAliveSettings(context, "Google") }
    private var scheduledOn = true
    private var transitionMs: Long? = null
    private var wakeAvailable = true

    @Before
    fun startManager() {
        shadowOf(context).grantPermissions("${context.packageName}.$NOT_EXPORTED_PERMISSION")
        config = AppConfig(context).apply {
            mqttEnabled = true
            mqttBrokerHost = "broker.example.invalid"
        }
        // The vendor default is 0 off Huawei and Honor; these tests exercise the wakeups.
        keepAliveSettings.wakeMinutesScheduledOn = 1
        manager = newManager()
        manager.start()
    }

    private fun newManager() = MqttStateManager(
            context,
            config,
            stateProvider = { MqttReportedState(screenOn = true, brightness = 128) },
            commandHandler = {},
            keepAliveSettings = keepAliveSettings,
            clientFactory = { uri, id, ping -> FakeClient(uri, id, ping).also { fake = it } },
            journal = { journal += it },
            scheduleWindow = { com.glance.screen.ScheduleWindow(scheduledOn, transitionMs) },
            wakeAvailable = wakeAvailable
        )

    @After
    fun stopManager() {
        manager.stop()
    }

    @Test
    fun theRetryAlarmIsArmedFromTheStartAndCancelledOnceConnected() {
        assertEquals(1, fake.connects.size)
        assertEquals(SystemClock.elapsedRealtime() + 60_000L, retryAlarm().getTriggerAtMs())

        fake.connectionSucceeds(reconnect = false)

        assertTrue(shadowAlarmManager.scheduledAlarms.isEmpty())
    }

    @Test
    fun aFailedFirstAttemptIsRetriedOnTheAlarm() {
        fake.connectFails()

        fireRetryAlarm()

        assertEquals(2, fake.connects.size)
        assertEquals(listOf("MQTT retry alarm: reconnecting"), journal)
        // The alarm replaced the pending Handler retry instead of running beside it.
        fake.connectFails()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500))
        assertEquals(2, fake.connects.size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000))
        assertEquals(3, fake.connects.size)
    }

    @Test
    fun aLostSessionIsReconnectedOnTheAlarmUntilItIsUp() {
        fake.connectionSucceeds(reconnect = false)

        fake.connectionLost()
        val armed = retryAlarm()
        assertEquals(SystemClock.elapsedRealtime() + 60_000L, armed.getTriggerAtMs())
        fireRetryAlarm()
        fireRetryAlarm()

        assertEquals(2, fake.reconnects)
        assertEquals(1, fake.connects.size)
        fake.connectionSucceeds(reconnect = true)
        assertTrue(shadowAlarmManager.scheduledAlarms.isEmpty())
    }

    @Test
    fun aFirstAttemptThatNeverAnswersIsAbandonedOnTheSecondAlarm() {
        fireRetryAlarm()
        assertEquals(1, fake.connects.size)
        assertEquals(0, fake.forcedDisconnects)

        fireRetryAlarm()

        assertEquals(1, fake.forcedDisconnects)
        assertEquals(2, fake.connects.size)
        assertEquals(
            listOf(
                "MQTT retry alarm: attempt in progress",
                "MQTT retry alarm: abandoning a stuck connection attempt",
                "MQTT retry alarm: reconnecting"
            ),
            journal
        )
    }

    @Test
    fun aReconnectThatNeverAnswersIsAbandonedOnTheSecondAlarm() {
        fake.connectionSucceeds(reconnect = false)
        fake.connectionLost()
        fake.reconnectFailure = MqttException(MqttException.REASON_CODE_CONNECT_IN_PROGRESS.toInt())

        fireRetryAlarm()
        assertEquals(0, fake.forcedDisconnects)
        fireRetryAlarm()

        assertEquals(1, fake.forcedDisconnects)
        // Once to find the attempt still running on each alarm, then once after abandoning it.
        assertEquals(3, fake.reconnects)
    }

    @Test
    fun anAttemptThatRunsOnlyOnceAtAnAlarmIsLeftAlone() {
        fireRetryAlarm()
        fake.connectFails()
        fireRetryAlarm()
        // A new attempt, so the count of alarms that found one running starts again.
        fireRetryAlarm()

        assertEquals(0, fake.forcedDisconnects)
    }

    @Test
    fun alarmsThatFindDifferentAttemptsRunningAbandonNone() {
        fireRetryAlarm()
        // That attempt fails, and the Handler starts the next one before the following alarm.
        fake.connectFails()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(2, fake.connects.size)

        fireRetryAlarm()

        assertEquals(0, fake.forcedDisconnects)
        assertEquals(
            listOf("MQTT retry alarm: attempt in progress", "MQTT retry alarm: attempt in progress"),
            journal
        )
    }

    @Test
    fun anAttemptPahoRunsOfItsOwnCountsAsRunning() {
        fake.connectFails()
        fake.connectFailure = MqttException(MqttException.REASON_CODE_CONNECT_IN_PROGRESS.toInt())

        fireRetryAlarm()
        fireRetryAlarm()

        assertEquals(1, fake.forcedDisconnects)
        assertEquals(
            listOf(
                "MQTT retry alarm: attempt in progress",
                "MQTT retry alarm: abandoning a stuck connection attempt",
                "MQTT retry alarm: reconnecting"
            ),
            journal
        )
    }

    @Test
    fun theConnectionAsksForMqtt311SoPahoAddsNoAttemptOfItsOwn() {
        assertEquals(MqttConnectOptions.MQTT_VERSION_3_1_1, manager.buildConnectOptions().mqttVersion)
    }

    @Test
    fun theSessionPersistsSoTheBrokerKeepsCommandsWhileGlanceIsAway() {
        assertFalse(manager.buildConnectOptions().isCleanSession)
    }

    @Test
    fun aCleanupOnlyConnectionEndsThePersistentSession() {
        manager.stop()
        config.mqttEnabled = false
        config.queueDiscoveryCleanup(
            MqttEndpoint.serverUri(config.mqttBrokerHost, config.mqttBrokerPort),
            "homeassistant/light/old/config"
        )
        manager = newManager()
        manager.start()

        assertTrue(manager.buildConnectOptions().isCleanSession)
        displayOff()
        assertTrue(wakeAlarms().isEmpty())
    }

    @Test
    fun recoveryBuildsDoNotWake() {
        manager.stop()
        wakeAvailable = false
        manager = newManager()
        manager.start()
        fake.connectionSucceeds(reconnect = false)

        displayOff()

        assertTrue(wakeAlarms().isEmpty())
    }

    @Test
    fun anOffWindowWithoutWakeupsWakesAtTheStartOfTheOnWindow() {
        fake.connectionSucceeds(reconnect = false)
        scheduledOn = false
        transitionMs = 120_000L

        displayOff()

        assertEquals(
            SystemClock.elapsedRealtime() + 120_000L + MqttStateManager.WINDOW_SLACK_MS,
            wakeAlarm().getTriggerAtMs()
        )
    }

    @Test
    fun aTimeZoneChangeRecomputesTheWakeAtTheNextWindow() {
        fake.connectionSucceeds(reconnect = false)
        scheduledOn = false
        transitionMs = 120_000L
        displayOff()

        transitionMs = 60_000L
        context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_TIMEZONE_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            SystemClock.elapsedRealtime() + 60_000L + MqttStateManager.WINDOW_SLACK_MS,
            wakeAlarm().getTriggerAtMs()
        )
    }

    @Test
    fun aClockCorrectionDoesNotPushThePendingWakeBack() {
        fake.connectionSucceeds(reconnect = false)
        displayOff()
        val due = wakeAlarm().getTriggerAtMs()

        // Half the interval later, a network time correction arrives.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_TIME_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(due, wakeAlarm().getTriggerAtMs())
    }

    @Test
    fun aWindowWithWakeupsKeepsItsIntervalWhenTheNextHasNone() {
        fake.connectionSucceeds(reconnect = false)
        transitionMs = 30_000L

        displayOff()

        assertEquals(SystemClock.elapsedRealtime() + 60_000L, wakeAlarm().getTriggerAtMs())
    }

    @Test
    fun aFailedProbeIsJournaledAndTheNextWakeProbesAgain() {
        fake.connectionSucceeds(reconnect = false)
        displayOff()

        fireWakeAlarm()
        fake.probes.last().onFailure(null, MqttException(MqttException.REASON_CODE_CONNECTION_LOST.toInt()))
        shadowOf(Looper.getMainLooper()).idle()
        fireWakeAlarm()

        assertTrue(journal.contains("MQTT wake: probe failed (reason=32109)"))
        assertEquals(2, fake.probes.size)
    }

    @Test
    fun theProbeGoesToItsOwnUnretainedTopic() {
        fake.connectionSucceeds(reconnect = false)
        displayOff()

        fireWakeAlarm()

        val (topic, message) = fake.publishes.last()
        assertTrue(topic.endsWith("/probe"))
        assertFalse(message.isRetained)
        assertEquals(1, message.qos)
    }

    @Test
    fun aLateAcknowledgementOfAnOldProbeLeavesTheNewOneTimed() {
        fake.connectionSucceeds(reconnect = false)
        displayOff()
        fireWakeAlarm()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MqttStateManager.PROBE_TIMEOUT_MS))
        assertEquals(1, fake.forcedDisconnects)
        fake.connectionSucceeds(reconnect = true)

        fireWakeAlarm()
        // Paho resent the first probe on the new connection, and its token completes now.
        fake.probes.first().onSuccess(null)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MqttStateManager.PROBE_TIMEOUT_MS))

        assertEquals(2, fake.forcedDisconnects)
    }

    @Test
    fun aReconnectRefusedWhilePahoIsStillDisconnectingIsTriedAgainShortly() {
        fake.connectionSucceeds(reconnect = false)
        displayOff()
        fake.disconnectingReconnects = 2

        fireWakeAlarm()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MqttStateManager.PROBE_TIMEOUT_MS))
        assertEquals(1, fake.reconnects)
        shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(2 * MqttStateManager.RECONNECT_AFTER_ABANDON_DELAY_MS)
        )

        assertEquals(3, fake.reconnects)
        assertEquals(0, fake.disconnectingReconnects)
    }

    @Test
    fun switchingMqttOffLeavesEverySubscriptionOfTheSession() {
        fake.connectionSucceeds(reconnect = false)
        config.mqttEnabled = false

        manager.removeDiscovery()

        assertEquals(
            listOf("glance/${MqttContract.sanitizeId(config.mqttDeviceId)}/light/set", "homeassistant/status"),
            fake.unsubscribed.single().toList()
        )
    }

    @Test
    fun aNewDiscoveryPrefixLeavesOnlyTheOldStatusTopic() {
        fake.connectionSucceeds(reconnect = false)
        config.mqttDiscoveryPrefix = "ha"

        manager.removeDiscovery()

        assertEquals(listOf("homeassistant/status"), fake.unsubscribed.single().toList())
    }

    @Test
    fun aFailedUnsubscribeQueuesACleanupThatEndsTheSessionLater() {
        fake.connectionSucceeds(reconnect = false)
        config.mqttEnabled = false

        manager.removeDiscovery()
        fake.publishListeners.forEach { it.onSuccess(null) }
        fake.unsubscribeListeners.single().onFailure(null, MqttException(MqttException.REASON_CODE_CONNECTION_LOST.toInt()))
        shadowOf(Looper.getMainLooper()).idle()

        val serverUri = MqttEndpoint.serverUri(config.mqttBrokerHost, config.mqttBrokerPort)
        assertEquals(
            setOf("homeassistant/light/glance_${MqttContract.sanitizeId(config.mqttDeviceId)}/config"),
            config.pendingDiscoveryCleanupTopics(serverUri)
        )
    }

    @Test
    fun anUnsubscribeThatNeverAnswersQueuesTheCleanupToo() {
        fake.connectionSucceeds(reconnect = false)
        config.mqttEnabled = false

        manager.removeDiscovery()
        fake.publishListeners.forEach { it.onSuccess(null) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))

        val serverUri = MqttEndpoint.serverUri(config.mqttBrokerHost, config.mqttBrokerPort)
        assertEquals(1, config.pendingDiscoveryCleanupTopics(serverUri).size)
    }

    @Test
    fun aDiscoveryRemovalConfirmedAfterTheTimeoutLeavesTheSessionCleanupQueued() {
        fake.connectionSucceeds(reconnect = false)
        config.mqttEnabled = false

        manager.removeDiscovery()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        // The removal of the light's discovery entry, whose topic the session cleanup shares.
        fake.publishListeners.forEach { it.onSuccess(null) }
        fake.unsubscribeListeners.single().onSuccess(null)
        shadowOf(Looper.getMainLooper()).idle()

        val serverUri = MqttEndpoint.serverUri(config.mqttBrokerHost, config.mqttBrokerPort)
        assertTrue(
            config.pendingDiscoveryCleanupTopics(serverUri).contains(
                "homeassistant/light/glance_${MqttContract.sanitizeId(config.mqttDeviceId)}/config"
            )
        )
    }

    @Test
    fun aSuccessfulCleanupQueuesNothing() {
        fake.connectionSucceeds(reconnect = false)
        config.mqttEnabled = false

        manager.removeDiscovery()
        fake.publishListeners.forEach { it.onSuccess(null) }
        fake.unsubscribeListeners.single().onSuccess(null)
        shadowOf(Looper.getMainLooper()).idle()

        val serverUri = MqttEndpoint.serverUri(config.mqttBrokerHost, config.mqttBrokerPort)
        assertTrue(config.pendingDiscoveryCleanupTopics(serverUri).isEmpty())
    }

    @Test
    fun aPendingCleanupMakesTheFirstConnectionCleanAndTheRestPersistent() {
        manager.stop()
        config.queueDiscoveryCleanup(
            MqttEndpoint.serverUri(config.mqttBrokerHost, config.mqttBrokerPort),
            "homeassistant/light/old/config"
        )
        manager = newManager()
        manager.start()
        val options = fake.connectOptions.single()!!
        // Commands queued while MQTT was off are dropped with the stale session.
        assertTrue(options.isCleanSession)

        fake.connectionSucceeds(reconnect = false)

        // Paho reconnects with the same options object.
        assertFalse(options.isCleanSession)
        assertFalse(manager.buildConnectOptions().isCleanSession)
    }

    @Test
    fun anUnchangedConfigurationLeavesTheSubscriptionsAlone() {
        fake.connectionSucceeds(reconnect = false)

        manager.removeDiscovery()

        assertTrue(fake.unsubscribed.isEmpty())
    }

    @Test
    fun theDisplayGoingOffArmsAWakeEveryMinuteInTheOnWindow() {
        fake.connectionSucceeds(reconnect = false)

        displayOff()

        assertEquals(SystemClock.elapsedRealtime() + 60_000L, wakeAlarm().getTriggerAtMs())
    }

    @Test
    fun theOffWindowLeavesItToTheKeepAliveByDefault() {
        fake.connectionSucceeds(reconnect = false)
        scheduledOn = false

        displayOff()

        assertTrue(wakeAlarms().isEmpty())
    }

    @Test
    fun anIntervalNoShorterThanTheKeepAliveArmsNoWake() {
        fake.connectionSucceeds(reconnect = false)
        scheduledOn = false
        // The keep-alive is 15 minutes without the alarm clock switch.
        keepAliveSettings.wakeMinutesScheduledOff = 15

        displayOff()

        assertTrue(wakeAlarms().isEmpty())
    }

    @Test
    fun theOffWindowIntervalAppliesThere() {
        fake.connectionSucceeds(reconnect = false)
        scheduledOn = false
        keepAliveSettings.wakeMinutesScheduledOff = 10

        displayOff()

        assertEquals(SystemClock.elapsedRealtime() + 600_000L, wakeAlarm().getTriggerAtMs())
    }

    @Test
    fun theDisplayTurningOnCancelsTheWake() {
        fake.connectionSucceeds(reconnect = false)
        displayOff()

        shadowOf(powerManager).setIsInteractive(true)
        context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_SCREEN_ON))
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(wakeAlarms().isEmpty())
    }

    @Test
    fun aWakeReconnectsALostSessionAtOnce() {
        fake.connectionSucceeds(reconnect = false)
        displayOff()
        fake.connectionLost()

        fireWakeAlarm()

        assertEquals(1, fake.reconnects)
        assertTrue(journal.contains("MQTT wake: reconnecting"))
        // The next wake is armed again.
        assertEquals(SystemClock.elapsedRealtime() + 60_000L, wakeAlarm().getTriggerAtMs())
    }

    @Test
    fun aWakeProbesASessionThatLooksUp() {
        fake.connectionSucceeds(reconnect = false)
        displayOff()

        fireWakeAlarm()
        fake.acknowledgeProbe()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MqttStateManager.PROBE_TIMEOUT_MS))

        assertEquals(1, fake.probes.size)
        assertEquals(0, fake.forcedDisconnects)
        assertEquals(0, fake.reconnects)
    }

    @Test
    fun anUnansweredProbeDropsTheSocketAndReconnects() {
        fake.connectionSucceeds(reconnect = false)
        displayOff()

        fireWakeAlarm()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MqttStateManager.PROBE_TIMEOUT_MS))

        assertEquals(1, fake.forcedDisconnects)
        assertEquals(1, fake.reconnects)
        assertTrue(journal.contains("MQTT wake: probe unanswered; reconnecting"))
        // The retry alarm backs the reconnect up, as after any loss.
        assertEquals(1, shadowAlarmManager.scheduledAlarms.count {
            shadowOf(it.operation).savedIntent.action?.startsWith(RETRY_ACTION_PREFIX) == true
        })
    }

    @Test
    fun stopCancelsTheWake() {
        fake.connectionSucceeds(reconnect = false)
        displayOff()

        manager.stop()

        assertTrue(wakeAlarms().isEmpty())
    }

    @Test
    fun stopCancelsTheRetryAlarm() {
        manager.stop()

        assertTrue(shadowAlarmManager.scheduledAlarms.isEmpty())
    }

    private val powerManager get() = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    private fun displayOff() {
        shadowOf(powerManager).setIsInteractive(false)
        context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun wakeAlarms(): List<ShadowAlarmManager.ScheduledAlarm> =
        shadowAlarmManager.scheduledAlarms.filter {
            shadowOf(it.operation).savedIntent.action?.startsWith(WAKE_ACTION_PREFIX) == true
        }

    private fun wakeAlarm(): ShadowAlarmManager.ScheduledAlarm = wakeAlarms().single()

    private fun fireWakeAlarm() {
        shadowAlarmManager.fireAlarm(wakeAlarm())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun retryAlarm(): ShadowAlarmManager.ScheduledAlarm =
        shadowAlarmManager.scheduledAlarms.single {
            shadowOf(it.operation).savedIntent.action?.startsWith(RETRY_ACTION_PREFIX) == true
        }

    private fun fireRetryAlarm() {
        shadowAlarmManager.fireAlarm(retryAlarm())
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Paho client that never opens a socket; the test plays the broker. */
    private class FakeClient(
        serverUri: String,
        clientId: String,
        pingSender: AlarmPingSender
    ) : MqttAsyncClient(serverUri, clientId, MemoryPersistence(), pingSender, null, ElapsedRealtimeTimer) {

        val connects = mutableListOf<IMqttActionListener>()
        /** The initial attempt Paho would still be running; its listener is told once it ends. */
        private var inFlight: IMqttActionListener? = null
        /** Thrown by connect(), as when Paho runs an attempt the manager did not start. */
        var connectFailure: MqttException? = null
        var reconnects = 0
        var forcedDisconnects = 0
        var reconnectFailure: MqttException? = null
        private var connected = false
        private var callback: MqttCallbackExtended? = null

        fun connectFails() {
            inFlight?.also { inFlight = null }
                ?.onFailure(null, MqttException(MqttException.REASON_CODE_SERVER_CONNECT_ERROR.toInt()))
        }

        fun connectionSucceeds(reconnect: Boolean) {
            connected = true
            reconnectFailure = null
            if (!reconnect) inFlight?.also { inFlight = null }?.onSuccess(null)
            callback?.connectComplete(reconnect, "tcp://broker.example.invalid:1883")
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun connectionLost() {
            connected = false
            callback?.connectionLost(MqttException(MqttException.REASON_CODE_CONNECTION_LOST.toInt()))
        }

        override fun setCallback(callback: MqttCallback?) {
            this.callback = callback as MqttCallbackExtended?
        }

        override fun connect(
            options: MqttConnectOptions?,
            userContext: Any?,
            callback: IMqttActionListener
        ): IMqttToken? {
            connectFailure?.let { throw it }
            connectOptions += options
            connects += callback
            inFlight = callback
            return null
        }

        override fun reconnect() {
            reconnects++
            if (disconnectingReconnects > 0) {
                disconnectingReconnects--
                throw MqttException(MqttException.REASON_CODE_CLIENT_DISCONNECTING.toInt())
            }
            reconnectFailure?.let { throw it }
        }

        override fun disconnectForcibly(
            quiesceTimeout: Long,
            disconnectTimeout: Long,
            sendDisconnectPacket: Boolean
        ) {
            forcedDisconnects++
            connected = false
            reconnectFailure = null
            connectFailure = null
            // Paho fails the pending connect on the calling thread, its callback thread stopped.
            inFlight?.also { inFlight = null }
                ?.onFailure(null, MqttException(MqttException.REASON_CODE_CLIENT_DISCONNECTING.toInt()))
        }

        override fun isConnected(): Boolean = connected

        override fun subscribe(topicFilters: Array<String>?, qos: IntArray?): IMqttToken? = null

        override fun publish(topic: String?, message: MqttMessage?): IMqttDeliveryToken? = null

        val publishes = mutableListOf<Pair<String, MqttMessage>>()
        val publishListeners = mutableListOf<IMqttActionListener>()
        val probes = mutableListOf<IMqttActionListener>()
        val unsubscribed = mutableListOf<Array<String>>()
        val unsubscribeListeners = mutableListOf<IMqttActionListener>()
        val connectOptions = mutableListOf<MqttConnectOptions?>()
        /** Reconnects refused as CLIENT_DISCONNECTING, as just after a forced disconnect. */
        var disconnectingReconnects = 0

        fun acknowledgeProbe() {
            probes.last().onSuccess(null)
        }

        override fun publish(
            topic: String,
            message: MqttMessage,
            userContext: Any?,
            callback: IMqttActionListener
        ): IMqttDeliveryToken? {
            publishes += topic to message
            publishListeners += callback
            if (topic.endsWith("/probe")) probes += callback
            return null
        }

        override fun unsubscribe(
            topicFilters: Array<String>,
            userContext: Any?,
            callback: IMqttActionListener
        ): IMqttToken? {
            unsubscribed += topicFilters
            unsubscribeListeners += callback
            return null
        }

        override fun close(force: Boolean) = Unit
    }

    private companion object {
        const val NOT_EXPORTED_PERMISSION = "DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        const val RETRY_ACTION_PREFIX = "com.glance.action.MQTT_RECONNECT"
        const val WAKE_ACTION_PREFIX = "com.glance.action.MQTT_WAKE"
    }
}
