package com.glance.screen

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.glance.config.AppConfig
import com.glance.kiosk.KioskService
import com.glance.maintenance.MaintenanceSettings
import com.glance.maintenance.NightlyMaintenancePolicy
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class ScheduleManagerTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val config = AppConfig(context)
    private val maintenance = MaintenanceSettings(context)
    private val alarms = shadowOf(context.getSystemService(AlarmManager::class.java))

    @Before
    fun scheduleRestarts() {
        // Off by default; these tests are about the restart's alarm.
        maintenance.nightlyRestartEnabled = true
    }

    @Test
    fun nightlyMaintenanceRunsAtTheQuietTimeWithoutAScreenSchedule() {
        config.scheduleEnabled = false

        ScheduleManager(context, config, maintenance).start()

        val alarm = alarms.scheduledAlarms.single()
        assertEquals(ScheduleManager.ACTION_NIGHTLY_MAINTENANCE, alarm.action())
        assertEquals(LocalTime.of(3, 30), alarm.localTime())
    }

    @Test
    fun nightlyMaintenanceRunsInsideTheScreenOffWindow() {
        config.scheduleEnabled = true
        config.screenOnTime = "06:00"
        config.screenOffTime = "22:30"

        ScheduleManager(context, config, maintenance).start(applyCurrentState = false)

        val alarm = alarms.scheduledAlarms
            .single { it.action() == ScheduleManager.ACTION_NIGHTLY_MAINTENANCE }
        assertEquals(LocalTime.of(22, 45), alarm.localTime())
        assertEquals(3, alarms.scheduledAlarms.size)
    }

    @Test
    fun switchingTheRestartOffCancelsItsAlarm() {
        ScheduleManager(context, config, maintenance).start()
        maintenance.nightlyRestartEnabled = false

        ScheduleManager(context, config, maintenance).start()

        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun aScheduledRebootAloneKeepsTheMaintenanceAlarm() {
        maintenance.nightlyRestartEnabled = false
        maintenance.tabletRebootEnabled = true
        config.scheduleEnabled = false

        ScheduleManager(context, config, maintenance).start()
        assertEquals(ScheduleManager.ACTION_NIGHTLY_MAINTENANCE, alarms.scheduledAlarms.single().action())

        ScheduleManager(context, config, maintenance).handleAlarm(ScheduleManager.ACTION_NIGHTLY_MAINTENANCE)
        assertEquals(
            KioskService.ACTION_NIGHTLY_MAINTENANCE,
            shadowOf(context as android.app.Application).nextStartedService?.action
        )
    }

    @Test
    fun stoppingTheScheduleCancelsTheRestartToo() {
        val manager = ScheduleManager(context, config, maintenance).also { it.start() }

        manager.stop()

        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun theMaintenanceAlarmReschedulesItselfAndAsksTheService() {
        val manager = ScheduleManager(context, config, maintenance)

        manager.handleAlarm(ScheduleManager.ACTION_NIGHTLY_MAINTENANCE)

        assertEquals(
            ScheduleManager.ACTION_NIGHTLY_MAINTENANCE,
            alarms.scheduledAlarms.single().action()
        )
        assertEquals(
            KioskService.ACTION_NIGHTLY_MAINTENANCE,
            shadowOf(context as android.app.Application).nextStartedService?.action
        )
    }

    @Test
    fun aStaleMaintenanceAlarmDoesNothingOnceTheRestartIsOff() {
        maintenance.nightlyRestartEnabled = false

        ScheduleManager(context, config, maintenance)
            .handleAlarm(ScheduleManager.ACTION_NIGHTLY_MAINTENANCE)

        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertNull(shadowOf(context as android.app.Application).nextStartedService)
    }

    @Test
    fun aSuspendedKioskIgnoresTheMaintenanceAlarm() {
        ScheduleManager(context, config, maintenance).start()
        config.isKioskSuspended = true

        ScheduleManager(context, config, maintenance)
            .handleAlarm(ScheduleManager.ACTION_NIGHTLY_MAINTENANCE)

        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertNull(shadowOf(context as android.app.Application).nextStartedService)
    }

    @Test
    fun aStaleScreenAlarmKeepsTheMaintenanceAlarm() {
        config.scheduleEnabled = false
        ScheduleManager(context, config, maintenance).start()

        ScheduleManager(context, config, maintenance).handleAlarm(ScheduleManager.ACTION_SCREEN_ON)

        assertEquals(
            ScheduleManager.ACTION_NIGHTLY_MAINTENANCE,
            alarms.scheduledAlarms.single().action()
        )
    }

    @Test
    fun theScreenOnAndTheMaintenanceAreAlarmClocks() {
        config.scheduleEnabled = true
        config.screenOnTime = "06:25"
        config.screenOffTime = "23:20"

        ScheduleManager(context, config, maintenance).start(applyCurrentState = false)

        val on = alarms.scheduledAlarms.single { it.action() == ScheduleManager.ACTION_SCREEN_ON }
        assertEquals(LocalTime.of(6, 25), on.localTime())
        assertNotNull(on.showIntent)
        assertEquals(
            on.triggerAtMs,
            shadowOf(on.operation).savedIntent.getLongExtra(ScheduleManager.EXTRA_SCHEDULED_AT, 0L)
        )
        val restart = alarms.scheduledAlarms
            .single { it.action() == ScheduleManager.ACTION_NIGHTLY_MAINTENANCE }
        assertEquals(LocalTime.of(23, 35), restart.localTime())
        assertNotNull(restart.showIntent)
        assertEquals(
            restart.triggerAtMs,
            shadowOf(restart.operation).savedIntent.getLongExtra(ScheduleManager.EXTRA_SCHEDULED_AT, 0L)
        )
        // Due while the display is still on, it needs no alarm clock.
        val off = alarms.scheduledAlarms.single { it.action() == ScheduleManager.ACTION_SCREEN_OFF }
        assertNull(off.showIntent)
    }

    @Test
    fun aMaintenanceAlarmHeldBackForHoursIsSkippedForTheNight() {
        config.scheduleEnabled = false
        val due = 1_000_000_000L

        ScheduleManager(context, config, maintenance).handleAlarm(
            ScheduleManager.ACTION_NIGHTLY_MAINTENANCE,
            scheduledAtMs = due,
            nowMs = due + NightlyMaintenancePolicy.MAX_POSTPONE_MS
        )

        assertTooLate(true)
        // The next night's alarm is set all the same.
        assertTrue(alarms.scheduledAlarms.any { it.action() == ScheduleManager.ACTION_NIGHTLY_MAINTENANCE })
    }

    @Test
    fun aMaintenanceAlarmThatIsOnlyLateTellsTheServiceHowLate() {
        config.scheduleEnabled = false
        val due = 1_000_000_000L
        val late = NightlyMaintenancePolicy.MAX_POSTPONE_MS - 60_000L

        ScheduleManager(context, config, maintenance).handleAlarm(
            ScheduleManager.ACTION_NIGHTLY_MAINTENANCE,
            scheduledAtMs = due,
            nowMs = due + late
        )

        val started = shadowOf(context as Application).nextStartedService
        assertEquals(KioskService.ACTION_NIGHTLY_MAINTENANCE, started.action)
        assertEquals(late, started.getLongExtra(KioskService.EXTRA_MAINTENANCE_LATE_MS, 0L))
        assertFalse(started.getBooleanExtra(KioskService.EXTRA_MAINTENANCE_TOO_LATE, true))
    }

    @Test
    fun aMaintenanceAlarmArrivingAfterTheOffWindowIsSkipped() {
        config.scheduleEnabled = true
        config.screenOnTime = "06:25"
        config.screenOffTime = "23:20"
        val due = LocalDate.of(2026, 11, 11).atTime(23, 35).atZone(ZoneId.systemDefault())
        val arrived = due.plusMinutes(410)

        ScheduleManager(context, config, maintenance).handleAlarm(
            ScheduleManager.ACTION_NIGHTLY_MAINTENANCE,
            scheduledAtMs = due.toInstant().toEpochMilli(),
            nowMs = arrived.toInstant().toEpochMilli()
        )

        assertTooLate(true)
    }

    @Test
    fun aMaintenanceAlarmLessThanThreeHoursLateButAfterTheOffWindowIsSkipped() {
        // Decided by the OFF window alone: 135 minutes stay under the three-hour limit.
        config.scheduleEnabled = true
        config.screenOnTime = "06:25"
        config.screenOffTime = "04:00"
        val due = LocalDate.of(2026, 11, 12).atTime(4, 15).atZone(ZoneId.systemDefault())

        ScheduleManager(context, config, maintenance).handleAlarm(
            ScheduleManager.ACTION_NIGHTLY_MAINTENANCE,
            scheduledAtMs = due.toInstant().toEpochMilli(),
            nowMs = due.plusMinutes(135).toInstant().toEpochMilli()
        )

        assertTooLate(true)
    }

    @Test
    fun aMaintenanceAlarmLateInsideTheOffWindowStillRuns() {
        config.scheduleEnabled = true
        config.screenOnTime = "06:25"
        config.screenOffTime = "04:00"
        val due = LocalDate.of(2026, 11, 12).atTime(4, 15).atZone(ZoneId.systemDefault())

        ScheduleManager(context, config, maintenance).handleAlarm(
            ScheduleManager.ACTION_NIGHTLY_MAINTENANCE,
            scheduledAtMs = due.toInstant().toEpochMilli(),
            nowMs = due.plusMinutes(90).toInstant().toEpochMilli()
        )

        assertTooLate(false)
    }

    @Test
    @Config(sdk = [31])
    fun withoutExactAlarmsTheMaintenanceStillKnowsItsDueTime() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        config.scheduleEnabled = true
        config.screenOnTime = "06:25"
        config.screenOffTime = "23:20"

        ScheduleManager(context, config, maintenance).start(applyCurrentState = false)

        val restart = alarms.scheduledAlarms
            .single { it.action() == ScheduleManager.ACTION_NIGHTLY_MAINTENANCE }
        val restartIntent = shadowOf(restart.operation).savedIntent
        assertEquals(restart.triggerAtMs, restartIntent.getLongExtra(ScheduleManager.EXTRA_SCHEDULED_AT, 0L))
        assertTrue(restartIntent.getBooleanExtra(ScheduleManager.EXTRA_INEXACT, false))
        // A screen alarm Doze may defer has no due time to be late against.
        val on = alarms.scheduledAlarms.single { it.action() == ScheduleManager.ACTION_SCREEN_ON }
        assertFalse(shadowOf(on.operation).savedIntent.hasExtra(ScheduleManager.EXTRA_SCHEDULED_AT))
    }

    @Test
    fun onlyAnAlarmHeldBackBeyondBatchingCountsAsLate() {
        val due = 1_000_000_000L

        assertNull(ScheduleManager.lateMinutes(due, due + 5 * 60_000L))
        assertEquals(10L, ScheduleManager.lateMinutes(due, due + 10 * 60_000L))
        assertEquals(79L, ScheduleManager.lateMinutes(due, due + 79 * 60_000L + 14_000L))
    }

    private fun assertTooLate(expected: Boolean) {
        val started = shadowOf(context as Application).nextStartedService
        assertEquals(KioskService.ACTION_NIGHTLY_MAINTENANCE, started.action)
        assertEquals(expected, started.getBooleanExtra(KioskService.EXTRA_MAINTENANCE_TOO_LATE, !expected))
    }

    private fun ShadowAlarmManager.ScheduledAlarm.action(): String? =
        shadowOf(operation).savedIntent.action

    private fun ShadowAlarmManager.ScheduledAlarm.localTime(): LocalTime =
        Instant.ofEpochMilli(triggerAtMs).atZone(ZoneId.systemDefault()).toLocalTime()

    @Test
    fun scheduledOnFollowsTheWindowAndHoldsAllDayWithoutASchedule() {
        val config = AppConfig(ApplicationProvider.getApplicationContext()).apply {
            scheduleEnabled = false
            screenOnTime = "06:25"
            screenOffTime = "23:20"
        }
        assertTrue(ScheduleManager.scheduledOn(config, LocalTime.of(3, 0)))

        config.scheduleEnabled = true
        assertFalse(ScheduleManager.scheduledOn(config, LocalTime.of(3, 0)))
        assertTrue(ScheduleManager.scheduledOn(config, LocalTime.of(6, 25)))
        assertFalse(ScheduleManager.scheduledOn(config, LocalTime.of(23, 20)))
    }

    @Test
    fun theNextTransitionIsTheNearerOfTheTwoTimes() {
        val config = AppConfig(ApplicationProvider.getApplicationContext()).apply {
            scheduleEnabled = true
            screenOnTime = "06:25"
            screenOffTime = "23:20"
        }
        val zone = ZoneId.of("Europe/Warsaw")
        fun at(hour: Int, minute: Int) = java.time.ZonedDateTime.of(2026, 12, 10, hour, minute, 0, 0, zone)

        assertEquals(25 * 60_000L, ScheduleManager.millisUntilNextTransition(config, at(6, 0)))
        assertEquals(20 * 60_000L, ScheduleManager.millisUntilNextTransition(config, at(23, 0)))
        // Past both times today, the ON time tomorrow is next.
        assertEquals((6 * 60 + 55) * 60_000L, ScheduleManager.millisUntilNextTransition(config, at(23, 30)))
        // Exactly at a transition, the next one is the other time.
        assertEquals((16 * 60 + 55) * 60_000L, ScheduleManager.millisUntilNextTransition(config, at(6, 25)))

        config.scheduleEnabled = false
        assertNull(ScheduleManager.millisUntilNextTransition(config, at(6, 0)))
    }

    @Test
    fun aTimeSkippedByTheSpringForwardIsReachedWhenTheGapEnds() {
        val config = AppConfig(ApplicationProvider.getApplicationContext()).apply {
            scheduleEnabled = true
            screenOnTime = "02:30"
            screenOffTime = "23:00"
        }
        val zone = ZoneId.of("Europe/Warsaw")
        // On 2026-03-29 the clock jumps from 02:00 to 03:00; the schedule reads 03:00 as ON.
        val before = java.time.ZonedDateTime.of(2026, 3, 29, 1, 59, 0, 0, zone)

        val window = ScheduleManager.windowAt(config, before)

        assertFalse(window.on)
        assertEquals(60_000L, window.millisUntilNextTransition)
        assertTrue(ScheduleManager.windowAt(config, before.plusMinutes(1)).on)
    }

    @Test
    fun aRepeatedTimeIsReachedAtItsFirstOccurrence() {
        val config = AppConfig(ApplicationProvider.getApplicationContext()).apply {
            scheduleEnabled = true
            screenOnTime = "02:30"
            screenOffTime = "23:00"
        }
        val zone = ZoneId.of("Europe/Warsaw")
        // On 2026-10-25 the clock goes back from 03:00 to 02:00, so 02:30 happens twice.
        val before = java.time.ZonedDateTime.of(2026, 10, 25, 2, 0, 0, 0, zone)
            .withEarlierOffsetAtOverlap()

        assertEquals(30 * 60_000L, ScheduleManager.millisUntilNextTransition(config, before))
    }

    @Test
    fun goingBackEndsAnOnWindowThatStartedInTheRepeatedHour() {
        val config = AppConfig(ApplicationProvider.getApplicationContext()).apply {
            scheduleEnabled = true
            screenOnTime = "02:30"
            screenOffTime = "23:00"
        }
        val zone = ZoneId.of("Europe/Warsaw")
        // 02:59 summer time, just before the clock goes back to 02:00 winter time.
        val lastSummerMinute = java.time.ZonedDateTime.of(2026, 10, 25, 2, 59, 0, 0, zone)
            .withEarlierOffsetAtOverlap()

        val window = ScheduleManager.windowAt(config, lastSummerMinute)

        assertTrue(window.on)
        assertEquals(60_000L, window.millisUntilNextTransition)
    }

    @Test
    fun theRepeatedOnTimeStartsTheWindowAgain() {
        val config = AppConfig(ApplicationProvider.getApplicationContext()).apply {
            scheduleEnabled = true
            screenOnTime = "02:30"
            screenOffTime = "23:00"
        }
        val zone = ZoneId.of("Europe/Warsaw")
        // The second 02:15, in winter time, lies in the OFF window again.
        val secondPass = java.time.ZonedDateTime.of(2026, 10, 25, 2, 15, 0, 0, zone)
            .withLaterOffsetAtOverlap()

        val window = ScheduleManager.windowAt(config, secondPass)

        assertFalse(window.on)
        assertEquals(15 * 60_000L, window.millisUntilNextTransition)
    }

    @Test
    fun theWindowAndItsTransitionComeFromOneClockSample() {
        val config = AppConfig(ApplicationProvider.getApplicationContext()).apply {
            scheduleEnabled = true
            screenOnTime = "06:25"
            screenOffTime = "23:20"
        }
        val zone = ZoneId.of("Europe/Warsaw")
        val justBefore = java.time.ZonedDateTime.of(2026, 12, 10, 23, 19, 59, 0, zone)

        val window = ScheduleManager.windowAt(config, justBefore)

        assertTrue(window.on)
        assertEquals(1_000L, window.millisUntilNextTransition)
    }
}
