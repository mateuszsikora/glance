package com.glance.mqtt

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock

/**
 * Wakes Glance at a set interval while the display is off, so a command Home Assistant sends
 * meanwhile arrives within that interval.
 *
 * With the display off on battery, EMUI's app hibernation freezes Glance seconds after the screen
 * goes dark, and the broker then sees the connection closed. The keep-alive alarm wakes Glance only
 * every 15 or 30 minutes, and a command sent in between waits that long in the broker's persistent
 * session. Each wakeup here gives the session a chance to reconnect and receive it.
 *
 * The alarm is a [DisplayAwareAlarm], set like the keep-alive: an alarm clock while the display is
 * off where [MqttKeepAliveSettings] asks for it, an exact wakeup alarm otherwise. It is armed when
 * the display turns off and cancelled when it turns on. [nextDelayMs] is read again for every
 * wakeup, so the interval follows the screen schedule's windows; 0 arms nothing until the display
 * next turns off. [onWake] runs on the main thread with a wake lock held for at most
 * [WAKE_LOCK_MS], long enough for one reconnect and the commands the broker kept; [settle] ends it
 * sooner once the session is known to be up.
 *
 * Its display receiver and the one inside [DisplayAwareAlarm] see the same broadcasts in no set
 * order. Either order ends the same: on SCREEN_OFF this one arms the alarm, as an alarm clock
 * where asked, and the other one re-arms only an alarm already armed; on SCREEN_ON this one
 * cancels, and a re-arm by the other one before it is cancelled with it, while one after it finds
 * nothing armed. A clock or time zone change arms it again for the sooner of the pending deadline
 * and a fresh one, since a delay to a schedule transition was computed on the old clock; the other
 * receiver's re-arm on a clock change installs the same deadline, before or after.
 *
 * [start], [stop] and [settle] run on the main thread, as the alarm and display receivers do.
 */
class MqttWakeAlarm(
    appContext: Context,
    clientKey: String,
    alarmClockWhileDisplayOff: () -> Boolean,
    private val nextDelayMs: () -> Long,
    private val onWake: () -> Unit
) {

    private val context = appContext.applicationContext
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val clientId = MqttContract.sanitizeId(clientKey)

    internal val action = "$ACTION_PREFIX.$clientId"

    private val alarm = DisplayAwareAlarm(
        context,
        action,
        clientId.hashCode(),
        alarmClockWhileDisplayOff,
        onFire = ::fire
    )

    private val wakeLock = powerManager
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
        .apply { setReferenceCounted(false) }

    private var displayReceiver: BroadcastReceiver? = null
    private var active = false

    /** Main thread only, like [stop]. */
    fun start() {
        if (active) return
        active = true
        alarm.register()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> armNext()
                    Intent.ACTION_SCREEN_ON -> alarm.cancel()
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED -> if (!powerManager.isInteractive) rearmSooner()
                }
            }
        }
        context.registerReceiver(
            receiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
        )
        displayReceiver = receiver
        if (!powerManager.isInteractive) armNext()
    }

    fun stop() {
        if (!active) return
        active = false
        displayReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        displayReceiver = null
        alarm.release()
        if (wakeLock.isHeld) runCatching { wakeLock.release() }
    }

    /**
     * The session is up, or the probe answered, so the wakeup has done its work: keeps the
     * processor up only for [SETTLE_MS] more, for the commands the broker hands over right after
     * the connection is accepted.
     */
    fun settle() {
        if (wakeLock.isHeld) wakeLock.acquire(SETTLE_MS)
    }

    private fun fire() {
        if (!active) return
        // A wakeup that raced the display turning on has nothing to do; the session is awake.
        if (powerManager.isInteractive) {
            alarm.cancel()
            return
        }
        armNext()
        wakeLock.acquire(WAKE_LOCK_MS)
        onWake()
    }

    /**
     * A delay to a schedule transition was computed on the old clock or zone, so it is computed
     * again; the sooner of the two deadlines stays. Elapsed realtime does not move with the clock,
     * so the pending interval keeps its deadline, and clock corrections that come more often than
     * the interval cannot keep pushing the wakeup back.
     */
    private fun rearmSooner() {
        val delayMs = nextDelayMs()
        if (delayMs <= 0L) {
            alarm.cancel()
            return
        }
        val fresh = SystemClock.elapsedRealtime() + delayMs
        val pending = alarm.peekDue()
        alarm.arm(if (pending > 0L) minOf(pending, fresh) else fresh)
    }

    private fun armNext() {
        val delayMs = nextDelayMs()
        if (delayMs <= 0L) {
            alarm.cancel()
            return
        }
        alarm.arm(SystemClock.elapsedRealtime() + delayMs)
    }

    companion object {
        private const val ACTION_PREFIX = "com.glance.action.MQTT_WAKE"
        private const val WAKE_LOCK_TAG = "glance:mqtt_wake"
        /** Covers a reconnect with its 10-second timeout, then the commands the broker kept. */
        internal const val WAKE_LOCK_MS = 20_000L
        /** Not reference counted, so acquiring again only shortens the timeout to this. */
        internal const val SETTLE_MS = 2_000L
    }
}
