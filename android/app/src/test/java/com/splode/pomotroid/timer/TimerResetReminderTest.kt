package com.splode.pomotroid.timer

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import com.splode.pomotroid.data.Db
import com.splode.pomotroid.reminder.ReminderScheduler
import com.splode.pomotroid.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class TimerResetReminderTest {
    private lateinit var context: Context
    private lateinit var db: Db
    private lateinit var scope: CoroutineScope
    private lateinit var engine: TimerEngine

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Db(context)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        engine = TimerEngine(context, scope, db)
        ReminderScheduler.cancel(context)
    }

    @After
    fun tearDown() {
        ReminderScheduler.cancel(context)
        scope.cancel()
        db.close()
    }

    @Test
    fun resetReplacesExistingReminderWithIdleAlarm() {
        val settings = Settings(reminderIntervalMins = 1)
        engine.updateSettings(settings)
        ReminderScheduler.onWorkCompleted(context, settings.copy(
            quietSnoozeUntil = System.currentTimeMillis() / 1000 + 3600,
        ))

        val before = System.currentTimeMillis()
        engine.reset()
        val after = System.currentTimeMillis()

        val alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .scheduledAlarms
        assertTrue(ReminderScheduler.isActive(context))
        assertEquals(1, alarms.size)
        assertTrue(alarms.single().triggerAtTime in (before + 60_000)..(after + 60_000))
        val intent = shadowOf(alarms.single().operation).savedIntent
        assertTrue(intent.getBooleanExtra(ReminderScheduler.EXTRA_IDLE, false))
        assertEquals(1, intent.getIntExtra(ReminderScheduler.EXTRA_POPUP_COUNT, 0))
    }

    @Test
    fun resetDoesNotScheduleWhenReminderDisabled() {
        ReminderScheduler.startIdleLoop(context, Settings())
        engine.updateSettings(Settings(reminderEnabled = false))

        engine.reset()

        val alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .scheduledAlarms
        assertFalse(ReminderScheduler.isActive(context))
        assertTrue(alarms.isEmpty())
    }

    @Test
    fun runningBreakKeepsWorkCompletionReminder() {
        val settings = Settings()
        ReminderScheduler.startIdleLoop(context, settings)

        ReminderScheduler.refreshIdleLoop(
            context, settings, TimerState(roundType = RoundType.SHORT_BREAK, isRunning = true),
        )

        assertTrue(ReminderScheduler.isActive(context))
        val alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .scheduledAlarms
        assertEquals(1, alarms.size)
    }

    @Test
    fun startingWorkCancelsReminderFromAnyEntryPoint() {
        engine.updateSettings(Settings())
        ReminderScheduler.startIdleLoop(context, Settings())

        engine.start()

        assertFalse(ReminderScheduler.isActive(context))
        val alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .scheduledAlarms
        assertTrue(alarms.isEmpty())
    }
}
