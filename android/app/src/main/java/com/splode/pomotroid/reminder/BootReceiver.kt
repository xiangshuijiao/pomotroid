package com.splode.pomotroid.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.splode.pomotroid.PomotroidApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * 开机自启：如果上次退出时提醒窗口期还没结束（用户一直没开始下一个番茄），
 * 重启后继续提醒，避免「重启手机就逃过提醒」。
 *
 * 注意：只有窗口期确实处于开启状态时才恢复，否则开机瞬间会误弹提醒。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as? PomotroidApp ?: return
        val settings = runBlocking { app.settingsStore.flow.first() }
        if (!settings.reminderEnabled) return
        if (app.timerEngine.state.value.isRunning) return

        // 关键：只有上次确实处于「番茄已结束、等待用户开始」的窗口期才恢复提醒
        if (!ReminderScheduler.isActive(context)) return

        ReminderScheduler.scheduleNext(
            context = context,
            settings = settings,
            popupCount = ReminderScheduler.popupCount(context).coerceAtLeast(2),
            workEndedAt = ReminderScheduler.workEndedAt(context),
        )
    }
}
