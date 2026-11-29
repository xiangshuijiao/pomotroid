package com.splode.pomotroid.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val Context.dataStore by preferencesDataStore(name = "settings")

/** 静默时段生效日。 */
@Serializable
enum class QuietDayScope {
    @kotlinx.serialization.SerialName("every_day")
    EVERY_DAY,

    @kotlinx.serialization.SerialName("workday")
    WORKDAY,

    @kotlinx.serialization.SerialName("rest_day")
    REST_DAY,
}

/**
 * 一段静默时段。时间用「当天第几分钟」（0–1439），支持跨午夜。
 */
@Serializable
data class QuietWindow(
    @kotlinx.serialization.SerialName("start_min") val startMin: Int = 22 * 60,
    @kotlinx.serialization.SerialName("end_min") val endMin: Int = 7 * 60,
    @kotlinx.serialization.SerialName("scope") val scope: QuietDayScope = QuietDayScope.EVERY_DAY,
    @kotlinx.serialization.SerialName("enabled") val enabled: Boolean = true,
) {
    /** 判断某个时刻是否落在本段内。 */
    fun contains(minuteOfDay: Int, isWorkday: Boolean): Boolean {
        if (!enabled) return false
        val scopeOk = when (scope) {
            QuietDayScope.EVERY_DAY -> true
            QuietDayScope.WORKDAY -> isWorkday
            QuietDayScope.REST_DAY -> !isWorkday
        }
        if (!scopeOk) return false
        val s = startMin.coerceIn(0, 1439)
        val e = endMin.coerceIn(0, 1439)
        if (s == e) return true
        return if (s < e) minuteOfDay in s until e else minuteOfDay >= s || minuteOfDay < e
    }
}

private val quietJson = Json { ignoreUnknownKeys = true }

private fun parseQuietWindows(raw: String?): List<QuietWindow> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        quietJson.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(QuietWindow.serializer()),
            raw,
        )
    }.getOrDefault(emptyList())
}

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
    /** 表盘样式：true = 倒计时（弧从满到空），false = 正计时（弧从空到满）。 */
    val dialCountdown: Boolean = true,
    // 提醒
    val reminderEnabled: Boolean = true,
    val reminderIntervalMins: Int = 10,
    val reminderFullscreen: Boolean = true,
    val reminderInitialStrong: Boolean = true,
    val reminderAutoDismiss: Boolean = false,
    val reminderAutoDismissSecs: Int = 15,
    val reminderVibrate: Boolean = true,
    /** 静默时段（多段，每段可独立指定生效日）。 */
    val quietWindows: List<QuietWindow> = emptyList(),
    /** 临时跳过提醒的截止时间（Unix 秒）。0 表示未启用。 */
    val quietSnoozeUntil: Long = 0,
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
    // 阿里云 OSS 云同步（最小化配置：只需 AccessKey 与 Bucket）
    val syncAccessKeyId: String = "",
    val syncAccessKeySecret: String = "",
    val syncBucket: String = "",
    val syncEndpoint: String = "",
    val syncEnabled: Boolean = false,
    val syncIntervalMins: Int = 10,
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

    /** 多段静默时段判定（含法定工作日区分）。 */
    fun isQuietNow(minuteOfDay: Int, isWorkday: Boolean): Boolean =
        quietWindows.any { it.contains(minuteOfDay, isWorkday) }

    /** 临时跳过是否仍然有效。 */
    fun isSnoozed(nowUnix: Long): Boolean = quietSnoozeUntil > nowUnix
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
            dialCountdown = p[K.dialCountdown] ?: true,
            reminderEnabled = p[K.reminderEnabled] ?: true,
            reminderIntervalMins = p[K.reminderIntervalMins] ?: 10,
            reminderFullscreen = p[K.reminderFullscreen] ?: true,
            reminderInitialStrong = p[K.reminderInitialStrong] ?: true,
            reminderAutoDismiss = p[K.reminderAutoDismiss] ?: false,
            reminderAutoDismissSecs = p[K.reminderAutoDismissSecs] ?: 15,
            reminderVibrate = p[K.reminderVibrate] ?: true,
            quietWindows = parseQuietWindows(p[K.quietWindows]),
            quietSnoozeUntil = (p[K.quietSnoozeUntil] ?: 0L),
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
            syncAccessKeyId = p[K.syncAccessKeyId] ?: "",
            syncAccessKeySecret = p[K.syncAccessKeySecret] ?: "",
            syncBucket = p[K.syncBucket] ?: "",
            syncEndpoint = p[K.syncEndpoint] ?: "",
            syncEnabled = p[K.syncEnabled] ?: false,
            syncIntervalMins = p[K.syncIntervalMins] ?: 10,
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

    suspend fun setLong(key: String, value: Long) {
        context.dataStore.edit { it[longPreferencesKey(key)] = value }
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
        val dialCountdown = booleanPreferencesKey("dial_countdown")
        val reminderEnabled = booleanPreferencesKey("reminder_enabled")
        val reminderIntervalMins = intPreferencesKey("reminder_interval_mins")
        val reminderFullscreen = booleanPreferencesKey("reminder_fullscreen")
        val reminderInitialStrong = booleanPreferencesKey("reminder_initial_strong")
        val reminderAutoDismiss = booleanPreferencesKey("reminder_auto_dismiss")
        val reminderAutoDismissSecs = intPreferencesKey("reminder_auto_dismiss_secs")
        val reminderVibrate = booleanPreferencesKey("reminder_vibrate")
        val quietWindows = stringPreferencesKey("quiet_windows")
        val quietSnoozeUntil = longPreferencesKey("quiet_snooze_until")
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
        val syncAccessKeyId = stringPreferencesKey("sync_access_key_id")
        val syncAccessKeySecret = stringPreferencesKey("sync_access_key_secret")
        val syncBucket = stringPreferencesKey("sync_bucket")
        val syncEndpoint = stringPreferencesKey("sync_endpoint")
        val syncEnabled = booleanPreferencesKey("sync_enabled")
        val syncIntervalMins = intPreferencesKey("sync_interval_mins")
    }

    private fun intKey(name: String) = intPreferencesKey(name)
    private fun boolKey(name: String) = booleanPreferencesKey(name)
    private fun stringKey(name: String) = stringPreferencesKey(name)
}
