package com.splode.pomotroid.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.splode.pomotroid.settings.Settings
import com.splode.pomotroid.timer.RoundType
import com.splode.pomotroid.timer.TimerState

/**
 * 番茄结束强提醒的调度器。
 *
 * 与桌面版逻辑一致：
 * 1. 工作段自然结束时立即弹一次（可配置重提醒/轻提醒）；
 * 2. 之后每隔 N 分钟再弹一次，直到用户手动开始下一个番茄；
 * 3. 休息可以自动开始，但下一个番茄必须手动点。
 *
 * Android 上「全屏置顶」由 [ReminderActivity] 实现，定时由 AlarmManager 驱动，
 * 这样即使进程被回收也能按时弹出。
 */
object ReminderScheduler {

    const val ACTION_REMINDER = "com.splode.pomotroid.action.REMINDER"
    const val EXTRA_STRONG = "strong"
    const val EXTRA_POPUP_COUNT = "popup_count"
    const val EXTRA_WORK_ENDED_AT = "work_ended_at"
    /** true：启动时的「督促开始工作」提醒（没有番茄刚结束）。 */
    const val EXTRA_IDLE = "idle"

    private const val REQ_REPEAT = 1001

    /** 提醒窗口期是否开启（工作段结束后、用户开始下一个番茄之前）。 */
    private const val PREFS = "reminder_state"
    private const val KEY_ACTIVE = "active"
    private const val KEY_WORK_ENDED_AT = "work_ended_at"
    private const val KEY_POPUP_COUNT = "popup_count"
    private const val KEY_PAUSED = "paused"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 提醒窗口期是否仍然有效。 */
    fun isActive(context: Context): Boolean = prefs(context).getBoolean(KEY_ACTIVE, false)

    private fun setActive(context: Context, active: Boolean, workEndedAt: Long = 0, popupCount: Int = 0, paused: Boolean = false) {
        prefs(context).edit()
            .putBoolean(KEY_ACTIVE, active)
            .putLong(KEY_WORK_ENDED_AT, workEndedAt)
            .putInt(KEY_POPUP_COUNT, popupCount)
            .putBoolean(KEY_PAUSED, paused)
            .apply()
    }

    fun workEndedAt(context: Context): Long = prefs(context).getLong(KEY_WORK_ENDED_AT, 0)

    fun popupCount(context: Context): Int = prefs(context).getInt(KEY_POPUP_COUNT, 0)

    /** 工作段结束：立即弹一次，并排好下一次。 */
    fun onWorkCompleted(context: Context, settings: Settings) {
        if (!settings.reminderEnabled) return
        val now = System.currentTimeMillis()
        setActive(context, true, now, 1)

        // 静默时段 / 临时跳过：不弹窗，但仍进入提醒窗口期，
        // 这样静默结束后下一次定时会正常弹出。
        if (isQuietNow(context, settings)) {
            scheduleNext(context, settings, popupCount = 2, workEndedAt = now)
            return
        }

        fire(context, settings, strong = settings.reminderInitialStrong, popupCount = 1, workEndedAt = now)
        scheduleNext(context, settings, popupCount = 2, workEndedAt = now)
    }

    /**
     * 启动时进入「督促开始工作」的提醒循环。
     *
     * 用户的核心诉求：**只要没在计时、也不在静默时段，就应该被定期督促**，
     * 而不是必须等一个番茄自然结束才进入提醒循环。否则刚开机/刚启动软件时
     * 永远收不到提醒，用户就一直拖着不开始。
     *
     * 与 [onWorkCompleted] 的区别：
     * - 不立即弹窗（刚启动就全屏霸屏太粗暴），只排下一次提醒；
     * - 静默时段内闹钟照常排，[ReminderReceiver] 每轮都会重新判断静默并跳过，
     *   静默一结束就自动恢复提醒（与番茄结束后的行为一致）。
     */
    fun startIdleLoop(context: Context, settings: Settings) {
        startWaitingLoop(context, settings, paused = false)
    }

    fun onTimerPaused(context: Context, settings: Settings) {
        startWaitingLoop(context, settings, paused = true)
    }

    private fun startWaitingLoop(context: Context, settings: Settings, paused: Boolean) {
        if (!settings.reminderEnabled) return
        // 已经在提醒窗口期（番茄刚结束）就不要重复启动
        if (isActive(context)) return
        val now = System.currentTimeMillis()
        setActive(context, true, now, 0, paused)
        scheduleNext(context, settings, popupCount = 1, workEndedAt = now, idle = true)
    }

    fun onTimerResumed(context: Context, roundType: RoundType) {
        if (roundType == RoundType.WORK || prefs(context).getBoolean(KEY_PAUSED, false)) {
            cancel(context)
        }
    }

    /**
     * 设置变更后重新评估空闲督促循环。
     *
     * - 关掉强提醒 → 结束循环；
     * - 工作计时中 → 结束循环；休息计时中保留已开启的循环；
     * - 空闲且未在提醒窗口期 → 启动循环。
     */
    fun refreshIdleLoop(context: Context, settings: Settings, timerState: TimerState) {
        if (!settings.reminderEnabled) {
            cancel(context)
            return
        }
        if (timerState.isRunning) {
            onTimerResumed(context, timerState.roundType)
            return
        }
        if (timerState.isPaused) onTimerPaused(context, settings) else startIdleLoop(context, settings)
    }

    /** 当前是否应静默（静默时段内，或处于临时跳过窗口）。 */
    fun isQuietNow(context: Context, settings: Settings): Boolean {
        val now = System.currentTimeMillis() / 1000
        if (settings.isSnoozed(now)) return true
        if (settings.quietWindows.isEmpty()) return false

        val isWorkday = com.splode.pomotroid.workday.Workday.cachedIsWorkday(
            context,
            com.splode.pomotroid.workday.Workday.todayString(),
        )
        return settings.isQuietNow(
            com.splode.pomotroid.workday.Workday.minuteOfDay(),
            isWorkday,
        )
    }

    /** 排下一次提醒。 */
    fun scheduleNext(
        context: Context,
        settings: Settings,
        popupCount: Int,
        workEndedAt: Long,
        idle: Boolean = false,
    ) {
        if (!settings.reminderEnabled) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val triggerAt = System.currentTimeMillis() + settings.reminderIntervalMins.coerceAtLeast(1) * 60_000L
        val pi = pendingIntent(
            context,
            strong = true,
            popupCount = popupCount,
            workEndedAt = workEndedAt,
            idle = idle || prefs(context).getBoolean(KEY_PAUSED, false),
        )

        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else true

        if (canExact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } else {
            // 没有精确闹钟权限时退化为非精确闹钟，仍能提醒，只是可能有几分钟偏差
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    /** 用户开始/重置下一轮：取消所有待触发的提醒，并关闭提醒窗口期。 */
    fun cancel(context: Context) {
        setActive(context, false)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(context, strong = true, popupCount = 0, workEndedAt = 0))
    }

    /**
     * 用户点了「临时静默 N 小时」。
     *
     * 只取消**已排好的下一次闹钟**，但保留提醒窗口期（active=true）；
     * 然后把下一次提醒排到静默结束那一刻，这样静默一结束就会继续提醒，
     * 而不是像 cancel() 那样把整个窗口期一起关掉、导致静默结束后永远不再提醒。
     */
    fun rescheduleAfterSnooze(context: Context, settings: Settings) {
        if (!settings.reminderEnabled) return
        // 用户已经开始/重置下一轮时没有提醒窗口期，不需要重排
        if (!isActive(context)) return

        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        // 先撤掉现有闹钟（用同一个 requestCode，Intent 内容不同也能命中）
        am.cancel(pendingIntent(context, strong = true, popupCount = 0, workEndedAt = 0))

        val nowMs = System.currentTimeMillis()
        val snoozeUntilMs = settings.quietSnoozeUntil * 1000L
        // 静默结束后再等一个正常间隔，避免静默刚结束就立刻弹
        val triggerAt = maxOf(
            snoozeUntilMs + settings.reminderIntervalMins.coerceAtLeast(1) * 60_000L,
            nowMs + 60_000L,
        )
        val pi = pendingIntent(
            context,
            strong = true,
            popupCount = popupCount(context) + 1,
            workEndedAt = workEndedAt(context),
            idle = prefs(context).getBoolean(KEY_PAUSED, false),
        )

        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else true

        if (canExact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    /** 立即弹出提醒 Activity。 */
    fun fire(
        context: Context,
        settings: Settings,
        strong: Boolean,
        popupCount: Int,
        workEndedAt: Long,
        idle: Boolean = false,
    ) {
        val intent = Intent(context, ReminderActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_STRONG, strong)
            putExtra(EXTRA_POPUP_COUNT, popupCount)
            putExtra(EXTRA_WORK_ENDED_AT, workEndedAt)
            putExtra(EXTRA_IDLE, idle)
            putExtra("fullscreen", settings.reminderFullscreen)
            putExtra("auto_dismiss_secs", if (strong || !settings.reminderAutoDismiss) 0 else settings.reminderAutoDismissSecs)
            putExtra("vibrate", settings.reminderVibrate)
            putExtra("interval_mins", settings.reminderIntervalMins)
        }
        context.startActivity(intent)
    }

    private fun pendingIntent(
        context: Context,
        strong: Boolean,
        popupCount: Int,
        workEndedAt: Long,
        idle: Boolean = false,
    ): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_REMINDER
            putExtra(EXTRA_STRONG, strong)
            putExtra(EXTRA_POPUP_COUNT, popupCount)
            putExtra(EXTRA_WORK_ENDED_AT, workEndedAt)
            putExtra(EXTRA_IDLE, idle)
        }
        return PendingIntent.getBroadcast(
            context,
            REQ_REPEAT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
