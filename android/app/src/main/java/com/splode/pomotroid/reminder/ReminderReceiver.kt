package com.splode.pomotroid.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.splode.pomotroid.PomotroidApp
import com.splode.pomotroid.timer.RoundType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

internal fun BroadcastReceiver.processReminderAsync(
    app: PomotroidApp,
    tag: String,
    block: suspend () -> Unit,
) {
    val pendingResult = goAsync()
    app.appScope.launch {
        try {
            withTimeout(8_000) { block() }
        } catch (e: CancellationException) {
            Log.w(tag, "Reminder processing cancelled or timed out", e)
            throw e
        } catch (e: java.io.IOException) {
            Log.e(tag, "Failed to read reminder settings", e)
        } finally {
            pendingResult.finish()
        }
    }
}

/**
 * 定时提醒的接收器：闹钟到点后弹出全屏提醒，并排好下一次。
 *
 * 只要用户还没手动开始下一个番茄，提醒就会一直循环下去。
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ReminderScheduler.ACTION_REMINDER) return

        val app = context.applicationContext as? PomotroidApp ?: return
        processReminderAsync(app, "ReminderReceiver") {
            handleReminder(context, intent, app)
        }
    }

    private suspend fun handleReminder(context: Context, intent: Intent, app: PomotroidApp) {
        val settings = app.settingsStore.flow.first()
        if (!settings.reminderEnabled) {
            ReminderScheduler.cancel(context)
            return
        }

        // 提醒窗口期已关闭（用户已开始下一轮，或从未结束过番茄）→ 不再打扰
        if (!ReminderScheduler.isActive(context)) return

        // 用户已经开始下一轮了，提醒窗口期结束
        val timerState = app.timerEngine.state.value
        if (timerState.isRunning && timerState.roundType == RoundType.WORK) {
            ReminderScheduler.cancel(context)
            return
        }

        // 静默时段 / 临时跳过：不弹窗，且把下一次提醒直接排到静默结束后，
        // 避免静默期内每 N 分钟空转一次闹钟（耗电且无意义）。
        if (ReminderScheduler.isQuietNow(context, settings)) {
            val nowMs = System.currentTimeMillis()
            val snoozeUntilMs = settings.quietSnoozeUntil * 1000L
            // 有临时跳过时按跳过结束时间排；否则（仅静默时段）按正常间隔继续
            if (settings.quietSnoozeUntil > 0 && snoozeUntilMs > nowMs) {
                ReminderScheduler.rescheduleAfterSnooze(context, settings)
            } else {
                ReminderScheduler.scheduleNext(
                    context,
                    settings,
                    ReminderScheduler.popupCount(context) + 1,
                    ReminderScheduler.workEndedAt(context),
                )
            }
            return
        }

        val popupCount = intent.getIntExtra(ReminderScheduler.EXTRA_POPUP_COUNT, 2)
        val workEndedAt = intent.getLongExtra(
            ReminderScheduler.EXTRA_WORK_ENDED_AT,
            ReminderScheduler.workEndedAt(context),
        )
        val idle = intent.getBooleanExtra(ReminderScheduler.EXTRA_IDLE, false)

        ReminderScheduler.fire(
            context = context,
            settings = settings,
            strong = true,
            popupCount = popupCount,
            workEndedAt = workEndedAt,
            idle = idle,
        )
        ReminderScheduler.scheduleNext(context, settings, popupCount + 1, workEndedAt, idle = idle)
    }
}
