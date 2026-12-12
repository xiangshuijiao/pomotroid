package com.splode.pomotroid.reminder

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import com.splode.pomotroid.PomotroidApp
import com.splode.pomotroid.settings.Settings
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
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
import org.robolectric.shadows.ShadowBroadcastPendingResult
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.time.Duration
import java.util.concurrent.TimeUnit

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

        val receiver = ReminderReceiver()
        val pending = attachPendingResult(receiver)
        receiver.onReceive(app, Intent(ReminderScheduler.ACTION_REMINDER))
        awaitBroadcast(pending)
        assertTrue(shadowOf(receiver).wentAsync())

        assertTrue(ReminderScheduler.isActive(app))
        assertEquals(1, shadowOf(alarms).scheduledAlarms.size)
    }

    @Test
    fun pausedWorkAlarmShowsStrongReminderRepeatsAndStopsAfterResume() {
        runBlocking {
            app.settingsStore.setLong("quiet_snooze_until", 0)
            app.settingsStore.setInt("reminder_interval_mins", 1)
        }
        app.timerEngine.start()
        runBlocking { app.timerEngine.confirmFocusTask("Task", "ABC-123") }
        app.timerEngine.pause()
        val first = shadowOf(shadowOf(alarms).scheduledAlarms.single().operation).savedIntent
        while (shadowOf(app).nextStartedActivity != null) { }
        val receiver = ReminderReceiver()
        val pending = attachPendingResult(receiver)
        receiver.onReceive(app, first)
        awaitBroadcast(pending)
        val popup = requireNotNull(shadowOf(app).nextStartedActivity)
        assertEquals(ReminderActivity::class.java.name, popup.component?.className)
        assertTrue(popup.getBooleanExtra(ReminderScheduler.EXTRA_STRONG, false))
        assertTrue(popup.getBooleanExtra(ReminderScheduler.EXTRA_IDLE, false))
        assertEquals(1, shadowOf(alarms).scheduledAlarms.size)
        app.timerEngine.resume()
        assertFalse(ReminderScheduler.isActive(app))
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
    }

    @Test
    fun pausedWorkSnoozeSuppressesPopupAndKeepsPauseAlarmForAfterQuietPeriod() {
        app.timerEngine.start()
        runBlocking { app.timerEngine.confirmFocusTask("Task", "ABC-123") }
        app.timerEngine.pause()
        val first = shadowOf(shadowOf(alarms).scheduledAlarms.single().operation).savedIntent
        while (shadowOf(app).nextStartedActivity != null) { }
        val until = System.currentTimeMillis() / 1000 + 3600
        runBlocking { app.settingsStore.setLong("quiet_snooze_until", until) }
        val receiver = ReminderReceiver()
        val pending = attachPendingResult(receiver)
        receiver.onReceive(app, first)
        awaitBroadcast(pending)
        assertEquals(null, shadowOf(app).nextStartedActivity)
        assertTrue(ReminderScheduler.isActive(app))
        val alarm = shadowOf(alarms).scheduledAlarms.single()
        assertTrue(alarm.triggerAtTime > until * 1000)
        assertTrue(shadowOf(alarm.operation).savedIntent.getBooleanExtra(ReminderScheduler.EXTRA_IDLE, false))
    }

    @Test
    fun bootRestoresAlarmWhenActiveStateSurvivesReboot() {
        ReminderScheduler.startIdleLoop(app, Settings())
        alarms.cancel(requireNotNull(shadowOf(alarms).scheduledAlarms.single().operation))
        assertTrue(ReminderScheduler.isActive(app))

        val receiver = BootReceiver()
        val pending = attachPendingResult(receiver)
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        awaitBroadcast(pending)
        assertTrue(shadowOf(receiver).wentAsync())

        assertTrue(ReminderScheduler.isActive(app))
        assertEquals(1, shadowOf(alarms).scheduledAlarms.size)
    }

    @Test
    fun slowSettingsReadDoesNotBlockReceiverAndFinishesAfterCompletion() {
        val receiver = ReminderReceiver()
        val pending = attachPendingResult(receiver)
        val read = CompletableDeferred<Unit>()
        receiver.processReminderAsync(app, "test") { read.await() }

        assertTrue(shadowOf(receiver).wentAsync())
        assertFalse(shadowOf(pending).future.isDone)
        read.complete(Unit)
        awaitBroadcast(pending)
    }

    @Test
    fun stalledSettingsReadFinishesBroadcastWithinEightSeconds() {
        val receiver = ReminderReceiver()
        val pending = attachPendingResult(receiver)
        val read = CompletableDeferred<Unit>()
        receiver.processReminderAsync(app, "test") { read.await() }

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(7))
        assertFalse(shadowOf(pending).future.isDone)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(shadowOf(pending).future.isDone)
    }

    @Test
    fun settingsReadFailureStillFinishesBroadcast() {
        val receiver = ReminderReceiver()
        val pending = attachPendingResult(receiver)
        receiver.processReminderAsync(app, "test") { throw java.io.IOException("read failed") }
        awaitBroadcast(pending)
    }

    @Test
    fun repeatedLaterAndSnoozeKeepOneAlarmAndAnActiveReminder() {
        runBlocking { app.settingsStore.setLong("quiet_snooze_until", 0) }
        ReminderScheduler.startIdleLoop(app, Settings())
        repeat(20) { index ->
            val receiver = ReminderReceiver()
            val pending = attachPendingResult(receiver)
            receiver.onReceive(app, Intent(ReminderScheduler.ACTION_REMINDER))
            awaitBroadcast(pending)
            assertTrue(ReminderScheduler.isActive(app))
            assertEquals(1, shadowOf(alarms).scheduledAlarms.size)

            val until = System.currentTimeMillis() / 1000 + (index + 1) * 3600L
            runBlocking { app.settingsStore.setLong("quiet_snooze_until", until) }
            ReminderScheduler.rescheduleAfterSnooze(app, Settings(quietSnoozeUntil = until))
            val snoozedReceiver = ReminderReceiver()
            val snoozedPending = attachPendingResult(snoozedReceiver)
            snoozedReceiver.onReceive(app, Intent(ReminderScheduler.ACTION_REMINDER))
            awaitBroadcast(snoozedPending)
            assertTrue(ReminderScheduler.isActive(app))
            assertEquals(1, shadowOf(alarms).scheduledAlarms.size)
            runBlocking { app.settingsStore.setLong("quiet_snooze_until", 0) }
        }
    }

    private fun attachPendingResult(receiver: BroadcastReceiver): BroadcastReceiver.PendingResult {
        val pending = ReflectionHelpers.callStaticMethod<BroadcastReceiver.PendingResult>(
            ShadowBroadcastPendingResult::class.java,
            "create",
            ClassParameter.from(Int::class.javaPrimitiveType!!, 0),
            ClassParameter.from(String::class.java, null),
            ClassParameter.from(Bundle::class.java, null),
            ClassParameter.from(Boolean::class.javaPrimitiveType!!, false),
        )
        ReflectionHelpers.callInstanceMethod<Unit>(
            receiver,
            "setPendingResult",
            ClassParameter.from(BroadcastReceiver.PendingResult::class.java, pending),
        )
        return pending
    }

    private fun awaitBroadcast(pending: BroadcastReceiver.PendingResult) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!shadowOf(pending).future.isDone && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Broadcast did not finish", shadowOf(pending).future.isDone)
    }
}
