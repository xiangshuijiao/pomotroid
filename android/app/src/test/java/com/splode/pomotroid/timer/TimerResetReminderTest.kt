package com.splode.pomotroid.timer

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import com.splode.pomotroid.data.Db
import com.splode.pomotroid.reminder.ReminderScheduler
import com.splode.pomotroid.settings.Settings
import com.splode.pomotroid.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class TimerResetReminderTest {
    private lateinit var context: Context
    private lateinit var db: Db
    private lateinit var scope: CoroutineScope
    private lateinit var engine: TimerEngine

    @Test
    fun jiraIssueIsMandatoryEvenWhenTempoDisabled() {
        engine.start()
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { engine.confirmFocusTask("Task", "") }
        }
        assertFalse(engine.state.value.isRunning)
        assertNotNull(engine.focusTaskRequest.value)
    }

    @Test
    fun tempoFailureDoesNotBlockDefaultModeButStrictModeKeepsPrompt() {
        val client = com.splode.pomotroid.tempo.TempoClient(context)
        client.saveConfig(com.splode.pomotroid.tempo.TempoConfig(enabled = true))
        engine.start()
        val warning = runBlocking { engine.confirmFocusTask("Task", "123") }
        assertNotNull(warning)
        assertTrue(engine.state.value.isRunning)
        assertEquals("Task", engine.state.value.focusTask)
        assertEquals("123", engine.state.value.focusIssue)
        engine.reset()
        client.saveConfig(com.splode.pomotroid.tempo.TempoConfig(enabled = true, requireSuccess = true))
        engine.start()
        assertThrows(java.io.IOException::class.java) {
            runBlocking { engine.confirmFocusTask("Task", "123") }
        }
        assertFalse(engine.state.value.isRunning)
        assertNotNull(engine.focusTaskRequest.value)
        assertEquals("123", runBlocking { SettingsStore(context).flow.first().focusJiraIssue })
        client.saveConfig(com.splode.pomotroid.tempo.TempoConfig())
    }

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
        assertFalse(engine.state.value.isRunning)
        assertTrue(ReminderScheduler.isActive(context))
        runBlocking { engine.confirmFocusTask("Test task", "ABC-123") }

        assertFalse(ReminderScheduler.isActive(context))
        val alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .scheduledAlarms
        assertTrue(alarms.isEmpty())
    }

    @Test
    fun emptyTaskAndCancellationDoNotStartFocusOrCancelReminder() {
        ReminderScheduler.startIdleLoop(context, Settings())
        engine.toggle()
        assertNotNull(engine.focusTaskRequest.value)
        assertFalse(engine.state.value.isRunning)
        assertEquals(-1L, engine.state.value.sessionId)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { engine.confirmFocusTask(" \t\n\u3000", "ABC-123") }
        }
        assertFalse(engine.state.value.isRunning)
        assertTrue(ReminderScheduler.isActive(context))
        engine.cancelFocusTask()
        assertNull(engine.focusTaskRequest.value)
        assertTrue(ReminderScheduler.isActive(context))
    }

    @Test
    fun reminderStartLeavesBreakUntouchedUntilTaskIsConfirmed() {
        engine.skip()
        engine.start()
        val breakState = engine.state.value
        engine.forceStartWork()
        assertEquals(breakState, engine.state.value)
        assertTrue(requireNotNull(engine.focusTaskRequest.value).forceWork)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { engine.confirmFocusTask("", "ABC-123") }
        }
        assertEquals(breakState, engine.state.value)
        runBlocking { engine.confirmFocusTask("Next task", "ABC-123") }
        assertEquals(RoundType.WORK, engine.state.value.roundType)
        assertTrue(engine.state.value.isRunning)
    }

    @Test
    fun confirmedTaskPersistsAndResumeDoesNotPromptAgain() {
        engine.start()
        runBlocking { engine.confirmFocusTask("  Finish report  ", "ABC-123") }
        assertEquals("Finish report", runBlocking { SettingsStore(context).flow.first().focusTop1 })
        engine.pause()
        engine.toggle()
        assertTrue(engine.state.value.isRunning)
        assertNull(engine.focusTaskRequest.value)
        engine.reset()
        engine.start()
        assertFalse(engine.state.value.isRunning)
        assertNotNull(engine.focusTaskRequest.value)
        engine.cancelFocusTask()
        assertEquals("Finish report", runBlocking { SettingsStore(context).flow.first().focusTop1 })
    }

    @Test
    fun pauseSchedulesFirstStrongReminderAtConfiguredIntervalAndResumeCancelsIt() {
        engine.updateSettings(Settings(reminderIntervalMins = 1))
        engine.start()
        runBlocking { engine.confirmFocusTask("Task", "ABC-123") }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(12))
        val before = System.currentTimeMillis()
        engine.pause()
        val after = System.currentTimeMillis()
        val paused = engine.state.value
        assertEquals(12, paused.elapsedSecs)
        val alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val alarm = alarms.scheduledAlarms.single()
        assertTrue(alarm.triggerAtTime in (before + 60_000)..(after + 60_000))
        val intent = shadowOf(alarm.operation).savedIntent
        assertTrue(intent.getBooleanExtra(ReminderScheduler.EXTRA_STRONG, false))
        assertTrue(intent.getBooleanExtra(ReminderScheduler.EXTRA_IDLE, false))
        engine.pause()
        assertEquals(alarm.triggerAtTime, alarms.scheduledAlarms.single().triggerAtTime)
        engine.resume()
        assertFalse(ReminderScheduler.isActive(context))
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertEquals(paused.sessionId, engine.state.value.sessionId)
        assertEquals(paused.elapsedSecs, engine.state.value.elapsedSecs)
    }

    @Test
    fun defaultPauseReminderStartRequiresTop1ThenStartsFromZero() {
        engine.start()
        runBlocking { engine.confirmFocusTask("Original task", "ABC-123") }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(12))
        engine.pause()
        val paused = engine.state.value
        engine.forceStartWork()
        assertEquals(paused, engine.state.value)
        assertNotNull(engine.focusTaskRequest.value)
        engine.cancelFocusTask()
        assertEquals(paused, engine.state.value)
        assertTrue(ReminderScheduler.isActive(context))
        engine.forceStartWork()
        runBlocking { engine.confirmFocusTask("New task", "ABC-123") }
        assertTrue(engine.state.value.isRunning)
        assertEquals(0, engine.state.value.elapsedSecs)
        assertTrue(engine.state.value.sessionId != paused.sessionId)
        assertFalse(ReminderScheduler.isActive(context))
    }

    @Test
    fun persistedResumeModeKeepsCurrentProgressWithoutTop1Prompt() {
        engine.start()
        runBlocking { engine.confirmFocusTask("Original task", "ABC-123") }
        runBlocking { SettingsStore(context).setBool("reminder_paused_start_new_work", false) }
        engine.updateSettings(runBlocking { SettingsStore(context).flow.first() })
        ShadowSystemClock.advanceBy(Duration.ofSeconds(12))
        engine.pause()
        val paused = engine.state.value
        engine.forceStartWork()
        assertTrue(engine.state.value.isRunning)
        assertNull(engine.focusTaskRequest.value)
        assertEquals(paused.elapsedSecs, engine.state.value.elapsedSecs)
        assertEquals(paused.sessionId, engine.state.value.sessionId)
        assertFalse(ReminderScheduler.isActive(context))
    }

    @Test
    fun breakResumeCancelsPauseOnlyAlarmButKeepsWorkCompletionReminder() {
        engine.updateSettings(Settings(reminderPausedStartNewWork = false))
        engine.skip()
        engine.start()
        engine.pause()
        assertTrue(ReminderScheduler.isActive(context))
        engine.forceStartWork()
        assertEquals(RoundType.SHORT_BREAK, engine.state.value.roundType)
        assertTrue(engine.state.value.isRunning)
        assertNull(engine.focusTaskRequest.value)
        assertFalse(ReminderScheduler.isActive(context))
        ReminderScheduler.onWorkCompleted(context, Settings(
            quietSnoozeUntil = System.currentTimeMillis() / 1000 + 3600,
        ))
        val alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val original = alarms.scheduledAlarms.single().triggerAtTime
        engine.pause()
        engine.resume()
        assertTrue(ReminderScheduler.isActive(context))
        assertEquals(original, alarms.scheduledAlarms.single().triggerAtTime)
    }

    @Test
    fun disabledRemindersStayDisabledWhilePaused() {
        engine.updateSettings(Settings(reminderEnabled = false))
        engine.start()
        runBlocking { engine.confirmFocusTask("Task", "ABC-123") }
        engine.pause()
        assertFalse(ReminderScheduler.isActive(context))
        assertTrue(shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .scheduledAlarms.isEmpty())
    }
}
