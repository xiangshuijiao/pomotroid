package com.splode.pomotroid.reminder

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import com.splode.pomotroid.PomotroidApp
import com.splode.pomotroid.settings.Settings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = PomotroidApp::class)
class ReminderReceiverTest {
    private lateinit var app: PomotroidApp
    private lateinit var alarms: AlarmManager

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as PomotroidApp
        alarms = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        ReminderScheduler.cancel(app)
    }

    @After
    fun tearDown() {
        ReminderScheduler.cancel(app)
    }

    @Test
    fun reminderDuringBreakKeepsRepeating() {
        val snoozeUntil = System.currentTimeMillis() / 1000 + 3600
        runBlocking { app.settingsStore.setLong("quiet_snooze_until", snoozeUntil) }
        app.timerEngine.skip()
        app.timerEngine.start()
        ReminderScheduler.onWorkCompleted(app, Settings(quietSnoozeUntil = snoozeUntil))

        ReminderReceiver().onReceive(app, Intent(ReminderScheduler.ACTION_REMINDER))

        assertTrue(ReminderScheduler.isActive(app))
        assertEquals(1, shadowOf(alarms).scheduledAlarms.size)
    }

    @Test
    fun bootRestoresAlarmWhenActiveStateSurvivesReboot() {
        ReminderScheduler.startIdleLoop(app, Settings())
        alarms.cancel(requireNotNull(shadowOf(alarms).scheduledAlarms.single().operation))
        assertTrue(ReminderScheduler.isActive(app))

        BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertTrue(ReminderScheduler.isActive(app))
        assertEquals(1, shadowOf(alarms).scheduledAlarms.size)
    }
}
