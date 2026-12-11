package com.glance.screen

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.glance.MainActivity
import com.glance.config.AppConfig
import com.glance.diagnostics.Diagnostics
import com.glance.kiosk.KioskService
import com.glance.maintenance.MaintenanceSettings
import com.glance.maintenance.NightlyMaintenancePolicy
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Calendar

/**
 * Persistent daily screen schedule and the nightly maintenance restart or reboot placed inside it.
 *
 * Alarms target the manifest-declared [ScheduleReceiver], so they remain actionable even when
 * MainActivity has been destroyed. The receiver delegates hardware work to [KioskService].
 */
class ScheduleManager(
    private val context: Context,
    private val config: AppConfig,
    private val maintenance: MaintenanceSettings = MaintenanceSettings(context)
) {

    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun start(applyCurrentState: Boolean = true) {
        scheduleNightlyMaintenance()
        if (!config.scheduleEnabled) {
            cancelScreenAlarms()
            Log.i(TAG, "Schedule disabled in config")
            return
        }

        val onTime = parseTime(config.screenOnTime, DEFAULT_ON_TIME)
        val offTime = parseTime(config.screenOffTime, DEFAULT_OFF_TIME)
        if (onTime == offTime) {
            cancelScreenAlarms()
            if (applyCurrentState) {
                dispatchScreenCommand(true)
            }
            Log.w(TAG, "Identical ON/OFF times mean always ON; no alarms scheduled")
            return
        }

        scheduleNextAlarm(ACTION_SCREEN_ON, onTime)
        scheduleNextAlarm(ACTION_SCREEN_OFF, offTime)
        if (applyCurrentState) {
            dispatchScreenCommand(shouldScreenBeOnNow())
        }
        Log.i(TAG, "Schedule started: ON=${config.screenOnTime}, OFF=${config.screenOffTime}")
    }

    fun stop() {
        cancelScreenAlarms()
        cancelAlarm(ACTION_NIGHTLY_MAINTENANCE)
        Log.i(TAG, "Schedule stopped")
    }

    /**
     * @param scheduledAtMs when the alarm was due, to journal one EMUI held back and to count a
     *   late night's maintenance from its time; null if unknown.
     * @param inexact the alarm was set without exact-alarm access, so Android may defer it.
     * @param nowMs when it arrived.
     */
    fun handleAlarm(
        action: String,
        scheduledAtMs: Long? = null,
        inexact: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ) {
        recordIfLate(action, scheduledAtMs, inexact, nowMs)
        if (config.isKioskSuspended) {
            stop()
            Log.i(TAG, "Ignoring schedule alarm while kiosk is suspended")
            return
        }
        if (action == ACTION_NIGHTLY_MAINTENANCE) {
            Log.i(TAG, "Nightly maintenance alarm fired")
            scheduleNightlyMaintenance()
            if (!maintenance.anyScheduled) return
            val lateMs = scheduledAtMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L
            val arrivedAt = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()).toLocalTime()
            // KioskService skips it, once it knows what tonight's maintenance would have been.
            dispatchKioskCommand(
                Intent(context, KioskService::class.java)
                    .setAction(KioskService.ACTION_NIGHTLY_MAINTENANCE)
                    .putExtra(KioskService.EXTRA_MAINTENANCE_LATE_MS, lateMs)
                    .putExtra(
                        KioskService.EXTRA_MAINTENANCE_TOO_LATE,
                        NightlyMaintenancePolicy.skipForTheNight(lateMs, offWindow(), arrivedAt)
                    )
            )
            return
        }
        if (!config.scheduleEnabled) {
            cancelScreenAlarms()
            return
        }

        val onTime = parseTime(config.screenOnTime, DEFAULT_ON_TIME)
        val offTime = parseTime(config.screenOffTime, DEFAULT_OFF_TIME)
        if (onTime == offTime) {
            start()
            return
        }

        when (action) {
            ACTION_SCREEN_ON -> {
                Log.i(TAG, "Schedule: screen ON alarm fired")
                dispatchScreenCommand(true)
                scheduleNextAlarm(ACTION_SCREEN_ON, onTime)
            }
            ACTION_SCREEN_OFF -> {
                Log.i(TAG, "Schedule: screen OFF alarm fired")
                dispatchScreenCommand(false)
                scheduleNextAlarm(ACTION_SCREEN_OFF, offTime)
            }
        }
    }

    private fun recordIfLate(action: String, scheduledAtMs: Long?, inexact: Boolean, nowMs: Long) {
        val minutes = lateMinutes(scheduledAtMs ?: return, nowMs) ?: return
        val name = when (action) {
            ACTION_SCREEN_ON -> "Screen ON"
            ACTION_SCREEN_OFF -> "Screen OFF"
            ACTION_NIGHTLY_MAINTENANCE -> "Nightly maintenance"
            else -> return
        }
        Diagnostics.record(
            "$name alarm arrived $minutes min late" +
                if (inexact) " (an inexact alarm, which Android may defer)" else ""
        )
    }

    private fun cancelScreenAlarms() {
        cancelAlarm(ACTION_SCREEN_ON)
        cancelAlarm(ACTION_SCREEN_OFF)
    }

    /**
     * Independent of the screen schedule: installations without an OFF window need the restart
     * too, at their quiet time instead.
     */
    private fun scheduleNightlyMaintenance() {
        if (!maintenance.anyScheduled) {
            cancelAlarm(ACTION_NIGHTLY_MAINTENANCE)
            return
        }
        val runTime = NightlyMaintenancePolicy.runTime(
            offWindow(),
            parseTime(maintenance.quietTime, DEFAULT_QUIET_TIME)
        )
        val nextRun = NightlyMaintenancePolicy.nextRun(LocalDateTime.now(), runTime)
        setAlarm(
            ACTION_NIGHTLY_MAINTENANCE,
            nextRun.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        )
        Log.i(TAG, "Nightly maintenance scheduled for $nextRun")
    }

    private fun offWindow(): NightlyMaintenancePolicy.ScreenOffWindow? =
        if (config.scheduleEnabled) {
            NightlyMaintenancePolicy.ScreenOffWindow(
                on = parseTime(config.screenOnTime, DEFAULT_ON_TIME),
                off = parseTime(config.screenOffTime, DEFAULT_OFF_TIME)
            )
        } else {
            null
        }

    private fun shouldScreenBeOnNow(): Boolean {
        val now = LocalTime.now()
        val onTime = parseTime(config.screenOnTime, DEFAULT_ON_TIME)
        val offTime = parseTime(config.screenOffTime, DEFAULT_OFF_TIME)
        return SchedulePolicy.shouldBeOn(now, onTime, offTime)
    }

    private fun scheduleNextAlarm(action: String, time: LocalTime) {
        val calendar = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, time.hour)
            set(Calendar.MINUTE, time.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) {
                add(Calendar.DAY_OF_MONTH, 1)
            }
        }
        setAlarm(action, calendar.timeInMillis)
    }

    private fun setAlarm(action: String, triggerAtMillis: Long) {
        val canScheduleExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            alarmManager.canScheduleExactAlarms()
        // A screen alarm has a due time to be late against only when exact; Doze may defer the
        // other kind. The maintenance keeps it either way: the skip for the night and its
        // postponement count from the due time, and an inexact one is journaled as such.
        val operation = getPendingIntent(
            action,
            triggerAtMillis.takeIf { canScheduleExact || action == ACTION_NIGHTLY_MAINTENANCE },
            exact = canScheduleExact
        )

        try {
            if (canScheduleExact && action != ACTION_SCREEN_OFF) {
                // With the display off EMUI may hold every ordinary alarm of Glance back until
                // morning: after a reboot inside the OFF window the screen-on came only when
                // someone woke the tablet by hand, and on another night the maintenance alarm,
                // due 15 minutes after the OFF, came at the 06:25 screen-on. An alarm clock is what
                // EMUI and Doze deliver on time. The OFF is due while the display is still on.
                alarmManager.setAlarmClock(
                    AlarmManager.AlarmClockInfo(triggerAtMillis, dashboardIntent()),
                    operation
                )
            } else if (canScheduleExact) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    operation
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    operation
                )
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Failed to schedule alarm for $action", e)
        }
    }

    private fun cancelAlarm(action: String) {
        alarmManager.cancel(getPendingIntent(action))
    }

    /**
     * @param triggerAtMillis travels along to measure lateness; extras do not affect matching.
     * @param exact false for an alarm Android may defer, which [EXTRA_INEXACT] tells the receiver.
     */
    private fun getPendingIntent(
        action: String,
        triggerAtMillis: Long? = null,
        exact: Boolean = true
    ): PendingIntent {
        val requestCode = when (action) {
            ACTION_SCREEN_ON -> REQUEST_CODE_ON
            ACTION_SCREEN_OFF -> REQUEST_CODE_OFF
            else -> REQUEST_CODE_MAINTENANCE
        }
        val intent = Intent(action).setClass(context, ScheduleReceiver::class.java)
        if (triggerAtMillis != null) intent.putExtra(EXTRA_SCHEDULED_AT, triggerAtMillis)
        if (!exact) intent.putExtra(EXTRA_INEXACT, true)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** What the system opens when someone taps the alarm clock it shows. */
    private fun dashboardIntent(): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_CODE_SHOW_DASHBOARD,
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun dispatchScreenCommand(screenOn: Boolean) {
        dispatchKioskCommand(
            Intent(context, KioskService::class.java)
                .setAction(KioskService.ACTION_COMMAND_SCREEN)
                .putExtra(KioskService.EXTRA_SCREEN_ON, screenOn)
        )
    }

    private fun dispatchKioskCommand(intent: Intent) {
        ContextCompat.startForegroundService(context, intent)
    }

    private fun parseTime(value: String, fallback: LocalTime): LocalTime =
        Companion.parseTime(value, fallback)

    companion object {
        private const val TAG = "ScheduleManager"
        const val ACTION_SCREEN_ON = "com.glance.action.SCHEDULE_SCREEN_ON"
        const val ACTION_SCREEN_OFF = "com.glance.action.SCHEDULE_SCREEN_OFF"
        const val ACTION_NIGHTLY_MAINTENANCE = "com.glance.action.NIGHTLY_MAINTENANCE"
        const val EXTRA_SCHEDULED_AT = "com.glance.extra.SCHEDULED_AT"
        const val EXTRA_INEXACT = "com.glance.extra.INEXACT"
        private const val REQUEST_CODE_ON = 2001
        private const val REQUEST_CODE_OFF = 2002
        private const val REQUEST_CODE_MAINTENANCE = 2003
        private const val REQUEST_CODE_SHOW_DASHBOARD = 2004
        /** Exact alarms land within seconds; EMUI's screen-off batching adds up to about 5 min. */
        private const val LATE_THRESHOLD_MS = 10 * 60_000L
        private val DEFAULT_ON_TIME = LocalTime.of(6, 0)
        private val DEFAULT_OFF_TIME = LocalTime.of(23, 0)
        private val DEFAULT_QUIET_TIME = LocalTime.parse(MaintenanceSettings.DEFAULT_QUIET_TIME)
        /** Both times occur within any two days; the third covers an offset change between. */
        private const val TRANSITION_HORIZON_DAYS = 3L

        /**
         * Whether [now] lies inside the screen schedule's ON window; always true without a
         * schedule, since the screen may then be meant on at any time.
         */
        fun scheduledOn(config: AppConfig, now: LocalTime = LocalTime.now()): Boolean {
            if (!config.scheduleEnabled) return true
            val onTime = parseTime(config.screenOnTime, DEFAULT_ON_TIME)
            val offTime = parseTime(config.screenOffTime, DEFAULT_OFF_TIME)
            return SchedulePolicy.shouldBeOn(now, onTime, offTime)
        }

        /**
         * Milliseconds from [now] to the schedule's next ON or OFF transition, whichever comes
         * first; null without a schedule or with identical times, which have no transitions.
         */
        fun millisUntilNextTransition(
            config: AppConfig,
            now: ZonedDateTime = ZonedDateTime.now()
        ): Long? = windowAt(config, now).millisUntilNextTransition

        /**
         * The window [now] lies in and the delay to the next transition, both from the same
         * clock sample, so a read on either side of a transition cannot pair one window with the
         * other's next transition.
         */
        fun windowAt(config: AppConfig, now: ZonedDateTime = ZonedDateTime.now()): ScheduleWindow {
            if (!config.scheduleEnabled) return ScheduleWindow(on = true, millisUntilNextTransition = null)
            val onTime = parseTime(config.screenOnTime, DEFAULT_ON_TIME)
            val offTime = parseTime(config.screenOffTime, DEFAULT_OFF_TIME)
            if (onTime == offTime) return ScheduleWindow(on = true, millisUntilNextTransition = null)
            val on = SchedulePolicy.shouldBeOn(now.toLocalTime(), onTime, offTime)
            return ScheduleWindow(
                on = on,
                millisUntilNextTransition = millisUntilWindowChanges(now, on, onTime, offTime)
            )
        }

        /**
         * The first instant after [now] at which [SchedulePolicy], reading the local clock,
         * leaves the window [on]. Between offset changes the local clock only moves forward, so
         * the window can change only where it reads one of the two times or where the offset
         * changes: each occurrence of the ON and OFF times (both of a time that repeats when the
         * clock goes back, and for a time skipped when it jumps forward, the end of that gap),
         * and each offset change itself, where the clock jumps across a time. A candidate counts
         * only if the window there differs, so going back from 02:59 to 02:00 across an 02:30 ON
         * time ends the ON window, and the repeated 02:30 starts it again.
         */
        private fun millisUntilWindowChanges(
            now: ZonedDateTime,
            on: Boolean,
            onTime: LocalTime,
            offTime: LocalTime
        ): Long? {
            val zone = now.zone
            val rules = zone.rules
            val horizon = now.toInstant().plus(Duration.ofDays(TRANSITION_HORIZON_DAYS))
            val candidates = mutableListOf<ZonedDateTime>()
            for (day in 0L until TRANSITION_HORIZON_DAYS) {
                val date = now.toLocalDate().plusDays(day)
                for (time in listOf(onTime, offTime)) {
                    val local = date.atTime(time)
                    val offsets = rules.getValidOffsets(local)
                    if (offsets.isEmpty()) {
                        candidates += rules.getTransition(local).instant.atZone(zone)
                    } else {
                        offsets.forEach { candidates += ZonedDateTime.ofStrict(local, it, zone) }
                    }
                }
            }
            var offsetChange = rules.nextTransition(now.toInstant())
            while (offsetChange != null && offsetChange.instant.isBefore(horizon)) {
                candidates += offsetChange.instant.atZone(zone)
                offsetChange = rules.nextTransition(offsetChange.instant)
            }
            return candidates
                .filter { it.isAfter(now) }
                .sortedBy { it.toInstant() }
                .firstOrNull { SchedulePolicy.shouldBeOn(it.toLocalTime(), onTime, offTime) != on }
                ?.let { Duration.between(now, it).toMillis() }
        }

        private fun parseTime(value: String, fallback: LocalTime): LocalTime {
            return runCatching { LocalTime.parse(value) }
                .onFailure { Log.w(TAG, "Invalid schedule time '$value', using $fallback") }
                .getOrDefault(fallback)
        }

        /** @return whole minutes late, or null while the delay is ordinary batching. */
        fun lateMinutes(scheduledAtMs: Long, nowMs: Long): Long? {
            val lateMs = nowMs - scheduledAtMs
            return if (lateMs >= LATE_THRESHOLD_MS) lateMs / 60_000L else null
        }
    }
}

/** Whether the schedule means the screen on now, and when that next changes; see [ScheduleManager.windowAt]. */
data class ScheduleWindow(val on: Boolean, val millisUntilNextTransition: Long?)

object SchedulePolicy {
    fun shouldBeOn(now: LocalTime, onTime: LocalTime, offTime: LocalTime): Boolean {
        if (onTime == offTime) return true
        return if (onTime < offTime) {
            !now.isBefore(onTime) && now.isBefore(offTime)
        } else {
            !now.isBefore(onTime) || now.isBefore(offTime)
        }
    }
}
