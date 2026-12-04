package com.splode.pomotroid.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.splode.pomotroid.PomotroidApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * 开机自启：重启后恢复提醒循环。
 *
 * 用户诉求：只要没在计时、也不在静默时段，就应该被定期督促开始工作。
 * 设备重启会清除系统闹钟，因此需要重新安排空闲提醒。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as? PomotroidApp ?: return
        val settings = runBlocking { app.settingsStore.flow.first() }
        if (!settings.reminderEnabled) return
        if (app.timerEngine.state.value.isRunning) return

        // AlarmManager 不会在设备重启后保留闹钟，但 active 标志会保留。
        ReminderScheduler.cancel(context)
        ReminderScheduler.startIdleLoop(context, settings)
    }
}