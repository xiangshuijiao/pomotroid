package com.splode.pomotroid.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "settings")

/**
 * 应用设置。键名与桌面版 `settings` 表保持一致，方便对照维护。
 */
data class Settings(
    // 计时
    val timeWorkSecs: Int = 1500,
    val timeShortBreakSecs: Int = 300,
    val timeLongBreakSecs: Int = 900,
    val workRounds: Int = 4,
    val autoStartBreak: Boolean = true,
    /** 下一个番茄永远需要手动开始，此开关仅用于显式声明该约束。 */
    val requireManualWork: Boolean = true,
    val shortBreaksEnabled: Boolean = true,
    val longBreaksEnabled: Boolean = true,
    // 提醒
    val reminderEnabled: Boolean = true,
    val reminderIntervalMins: Int = 10,
    val reminderFullscreen: Boolean = true,
    val reminderInitialStrong: Boolean = true,
    val reminderAutoDismiss: Boolean = false,
    val reminderAutoDismissSecs: Int = 15,
    val reminderVibrate: Boolean = true,
    /** 静默时段：该时间段内不弹强提醒（避免睡觉时被打扰）。 */
    val quietHoursEnabled: Boolean = false,
    /** 静默开始小时（0-23）。 */
    val quietStartHour: Int = 23,
    /** 静默结束小时（0-23）。 */
    val quietEndHour: Int = 7,
    // 悬浮球
    val floatingBallEnabled: Boolean = false,
    val floatingBallOpacity: Int = 90,
    val floatingBallSize: Int = 120,
    val floatingBallAlwaysOnTop: Boolean = true,
    // 外观
    val themeMode: String = "auto",
    val themeLight: String = "Pomotroid Light",
    val themeDark: String = "Pomotroid",
    // 其他
    val notifications: Boolean = true,
    val tickSounds: Boolean = false,
    val language: String = "auto",
    // GitHub 云同步
    val syncToken: String = "",
    val syncRepo: String = "",
    val syncBranch: String = "main",
    val syncEnabled: Boolean = false,
    val syncIntervalMins: Int = 30,
) {
    /**
     * 当前是否处于静默时段。
     *
     * 支持跨午夜区间（如 23 → 7）。
     */
    fun isInQuietHours(nowHour: Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)): Boolean {
        if (!quietHoursEnabled) return false
        val s = quietStartHour.coerceIn(0, 23)
        val e = quietEndHour.coerceIn(0, 23)
        return if (s == e) false
        else if (s < e) nowHour in s until e
        else nowHour >= s || nowHour < e
    }
}

class SettingsStore(private val context: Context) {

    val flow: Flow<Settings> = context.dataStore.data.map { p ->
        Settings(
            timeWorkSecs = p[K.timeWorkSecs] ?: 1500,
            timeShortBreakSecs = p[K.timeShortBreakSecs] ?: 300,
            timeLongBreakSecs = p[K.timeLongBreakSecs] ?: 900,
            workRounds = p[K.workRounds] ?: 4,
            autoStartBreak = p[K.autoStartBreak] ?: true,
            requireManualWork = p[K.requireManualWork] ?: true,
            shortBreaksEnabled = p[K.shortBreaksEnabled] ?: true,
            longBreaksEnabled = p[K.longBreaksEnabled] ?: true,
            reminderEnabled = p[K.reminderEnabled] ?: true,
            reminderIntervalMins = p[K.reminderIntervalMins] ?: 10,
            reminderFullscreen = p[K.reminderFullscreen] ?: true,
            reminderInitialStrong = p[K.reminderInitialStrong] ?: true,
            reminderAutoDismiss = p[K.reminderAutoDismiss] ?: false,
            reminderAutoDismissSecs = p[K.reminderAutoDismissSecs] ?: 15,
            reminderVibrate = p[K.reminderVibrate] ?: true,
            quietHoursEnabled = p[K.quietHoursEnabled] ?: false,
            quietStartHour = p[K.quietStartHour] ?: 23,
            quietEndHour = p[K.quietEndHour] ?: 7,
            floatingBallEnabled = p[K.floatingBallEnabled] ?: false,
            floatingBallOpacity = p[K.floatingBallOpacity] ?: 90,
            floatingBallSize = p[K.floatingBallSize] ?: 120,
            floatingBallAlwaysOnTop = p[K.floatingBallAlwaysOnTop] ?: true,
            themeMode = p[K.themeMode] ?: "auto",
            themeLight = p[K.themeLight] ?: "Pomotroid Light",
            themeDark = p[K.themeDark] ?: "Pomotroid",
            notifications = p[K.notifications] ?: true,
            tickSounds = p[K.tickSounds] ?: false,
            language = p[K.language] ?: "auto",
            syncToken = p[K.syncToken] ?: "",
            syncRepo = p[K.syncRepo] ?: "",
            syncBranch = p[K.syncBranch] ?: "main",
            syncEnabled = p[K.syncEnabled] ?: false,
            syncIntervalMins = p[K.syncIntervalMins] ?: 30,
        )
    }

    suspend fun setInt(key: String, value: Int) {
        context.dataStore.edit { it[intKey(key)] = value }
    }

    suspend fun setBool(key: String, value: Boolean) {
        context.dataStore.edit { it[boolKey(key)] = value }
    }

    suspend fun setString(key: String, value: String) {
        context.dataStore.edit { it[stringKey(key)] = value }
    }

    private object K {
        val timeWorkSecs = intPreferencesKey("time_work_secs")
        val timeShortBreakSecs = intPreferencesKey("time_short_break_secs")
        val timeLongBreakSecs = intPreferencesKey("time_long_break_secs")
        val workRounds = intPreferencesKey("work_rounds")
        val autoStartBreak = booleanPreferencesKey("auto_start_break")
        val requireManualWork = booleanPreferencesKey("require_manual_work")
        val shortBreaksEnabled = booleanPreferencesKey("short_breaks_enabled")
        val longBreaksEnabled = booleanPreferencesKey("long_breaks_enabled")
        val reminderEnabled = booleanPreferencesKey("reminder_enabled")
        val reminderIntervalMins = intPreferencesKey("reminder_interval_mins")
        val reminderFullscreen = booleanPreferencesKey("reminder_fullscreen")
        val reminderInitialStrong = booleanPreferencesKey("reminder_initial_strong")
        val reminderAutoDismiss = booleanPreferencesKey("reminder_auto_dismiss")
        val reminderAutoDismissSecs = intPreferencesKey("reminder_auto_dismiss_secs")
        val reminderVibrate = booleanPreferencesKey("reminder_vibrate")
        val quietHoursEnabled = booleanPreferencesKey("quiet_hours_enabled")
        val quietStartHour = intPreferencesKey("quiet_start_hour")
        val quietEndHour = intPreferencesKey("quiet_end_hour")
        val floatingBallEnabled = booleanPreferencesKey("floating_ball_enabled")
        val floatingBallOpacity = intPreferencesKey("floating_ball_opacity")
        val floatingBallSize = intPreferencesKey("floating_ball_size")
        val floatingBallAlwaysOnTop = booleanPreferencesKey("floating_ball_always_on_top")
        val themeMode = stringPreferencesKey("theme_mode")
        val themeLight = stringPreferencesKey("theme_light")
        val themeDark = stringPreferencesKey("theme_dark")
        val notifications = booleanPreferencesKey("notifications")
        val tickSounds = booleanPreferencesKey("tick_sounds")
        val language = stringPreferencesKey("language")
        val syncToken = stringPreferencesKey("sync_token")
        val syncRepo = stringPreferencesKey("sync_repo")
        val syncBranch = stringPreferencesKey("sync_branch")
        val syncEnabled = booleanPreferencesKey("sync_enabled")
        val syncIntervalMins = intPreferencesKey("sync_interval_mins")
    }

    private fun intKey(name: String) = intPreferencesKey(name)
    private fun boolKey(name: String) = booleanPreferencesKey(name)
    private fun stringKey(name: String) = stringPreferencesKey(name)
}
