package com.glance.mqtt

import android.content.Context
import android.os.Build

/**
 * Whether [AlarmPingSender] sets the MQTT keep-alive as an alarm clock while the display is off.
 *
 * On battery with the display off, EMUI's app hibernation freezes Glance about eight seconds after
 * the screen goes dark, although Glance is the app on screen. It holds back Glance's broadcasts,
 * ordinary exact alarms included, and releases its wake locks, so the keep-alive stops until the
 * display wakes or a charger is connected; the broker drops the session meanwhile. Alarm clocks
 * still wake Glance on time. On a 3 GB Huawei tablet with Android 8 this kept the session up
 * through a whole night on battery, with one ping every 15 minutes, all on time.
 *
 * With the switch on, the session's keep-alive is also 30 minutes instead of 15
 * ([MqttStateManager.keepAliveSeconds]). The alarm clock arrives on time; the five-minute batch
 * an ordinary alarm can take once the display is on still fits the broker's grace.
 *
 * An alarm clock is not what the API is for. Android reports it as the next alarm, and it keeps
 * the device out of deep Doze while the display is off: Doze does not go idle while an alarm that
 * wakes the device from idle is less than an hour away, so every app runs without its limits. Other
 * vendors deliver the ordinary alarm through Doze, so the switch defaults on only for Huawei and
 * Honor devices. On the test tablet the kernel's unreclaimable memory also grew on the nights the
 * keep-alive woke Glance, while the processor stayed awake: 23-28 MB a night with 15 minutes, 5-11
 * MB with 30. Only a reboot releases it ([com.glance.diagnostics.KernelMemoryTrend]), so the owner
 * should also schedule tablet reboots.
 *
 * Deliberately kept out of [com.glance.config.AppConfig], like
 * [com.glance.diagnostics.DiagnosticSettings]: recovery builds require the configuration readers
 * and writers to stay byte-identical to the release being restored.
 */
class MqttKeepAliveSettings(
    context: Context,
    private val manufacturer: String = Build.MANUFACTURER.orEmpty()
) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var alarmClockWhileDisplayOff: Boolean
        get() = prefs.getBoolean(KEY_ALARM_CLOCK, defaultFor(manufacturer))
        set(value) = prefs.edit().putBoolean(KEY_ALARM_CLOCK, value).apply()

    /**
     * Minutes between the wakeups that check the session while the display is off inside the
     * screen schedule's ON window, or all day without a schedule; one of [WAKE_MINUTES]. 0 leaves
     * it to the keep-alive. See [MqttWakeAlarm]. Every minute by default on the vendors whose app
     * hibernation closes the session ([defaultFor]); elsewhere the session survives the display
     * going off, so commands arrive at once and the default is 0.
     */
    var wakeMinutesScheduledOn: Int
        get() = prefs.getInt(KEY_WAKE_ON, wakeOnDefault).takeIf { it in WAKE_MINUTES }
            ?: wakeOnDefault
        set(value) = prefs.edit().putInt(KEY_WAKE_ON, value).apply()

    /** As [wakeMinutesScheduledOn], inside the schedule's OFF window. */
    var wakeMinutesScheduledOff: Int
        get() = prefs.getInt(KEY_WAKE_OFF, DEFAULT_WAKE_MINUTES_OFF).takeIf { it in WAKE_MINUTES }
            ?: DEFAULT_WAKE_MINUTES_OFF
        set(value) = prefs.edit().putInt(KEY_WAKE_OFF, value).apply()

    private val wakeOnDefault = defaultWakeMinutesOnFor(manufacturer)

    companion object {
        private const val PREFS_NAME = "glance_mqtt_keep_alive"
        private const val KEY_ALARM_CLOCK = "alarm_clock_while_display_off"
        private const val KEY_WAKE_ON = "wake_minutes_scheduled_on"
        private const val KEY_WAKE_OFF = "wake_minutes_scheduled_off"

        /** 0 means no wakeups of their own: only the keep-alive, as before they existed. */
        val WAKE_MINUTES = listOf(0, 1, 2, 5, 10, 15)
        const val DEFAULT_WAKE_MINUTES_OFF = 0

        fun defaultWakeMinutesOnFor(manufacturer: String): Int = if (defaultFor(manufacturer)) 1 else 0

        /** Vendors whose app hibernation is known to hold the ordinary keep-alive alarm back. */
        private val HIBERNATING_VENDORS = setOf("huawei", "honor")

        fun defaultFor(manufacturer: String): Boolean =
            manufacturer.trim().lowercase() in HIBERNATING_VENDORS
    }
}
