package com.splode.pomotroid.timer

import com.splode.pomotroid.settings.Settings

enum class RoundType(val key: String) {
    WORK("work"),
    SHORT_BREAK("short-break"),
    LONG_BREAK("long-break");

    companion object {
        fun fromKey(k: String): RoundType = entries.firstOrNull { it.key == k } ?: WORK
    }
}

/**
 * 计时器状态快照。`elapsedSecs` 由「开始时刻 + 累计暂停时长」推导，
 * 因此进程被杀后重建也能恢复正确进度。
 */
data class TimerState(
    val roundType: RoundType = RoundType.WORK,
    val totalSecs: Int = 1500,
    val elapsedSecs: Int = 0,
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    /** 当前是第几个番茄（1-based），用于决定何时进入长休息。 */
    val roundIndex: Int = 1,
    /**
     * 今天已真实完成的番茄数（来自数据库，跳过/重置不计入）。
     * 界面只展示这个值，避免与历史统计不一致。
     */
    val completedToday: Int = 0,
    /** 本轮在数据库中的行 id，用于结束时标记完成。 */
    val sessionId: Long = -1,
    /** 本轮开始时的 Unix 秒，用于写入 sessions.started_at。 */
    val startedAtEpoch: Long = 0,
    val focusTask: String = "",
    val focusIssue: String = "",
) {
    val remainingSecs: Int get() = (totalSecs - elapsedSecs).coerceAtLeast(0)
    val progress: Float get() = if (totalSecs <= 0) 0f else (elapsedSecs.toFloat() / totalSecs).coerceIn(0f, 1f)
}

/**
 * 纯逻辑的番茄序列控制器：决定下一轮是工作、短休息还是长休息。
 *
 * 与桌面版一致：每完成 [Settings.workRounds] 个番茄进入一次长休息。
 */
object Sequence {

    fun durationFor(type: RoundType, s: Settings): Int = when (type) {
        RoundType.WORK -> s.timeWorkSecs
        RoundType.SHORT_BREAK -> s.timeShortBreakSecs
        RoundType.LONG_BREAK -> s.timeLongBreakSecs
    }.coerceAtLeast(1)

    /**
     * 计算下一轮类型。
     *
     * @param current 刚结束的轮次
     * @param roundIndex 刚结束的番茄序号（1-based，仅对 WORK 有意义）
     */
    fun next(current: RoundType, roundIndex: Int, s: Settings): RoundType = when (current) {
        RoundType.WORK -> when {
            !s.shortBreaksEnabled && !s.longBreaksEnabled -> RoundType.WORK
            roundIndex % s.workRounds.coerceAtLeast(1) == 0 && s.longBreaksEnabled -> RoundType.LONG_BREAK
            s.shortBreaksEnabled -> RoundType.SHORT_BREAK
            else -> RoundType.LONG_BREAK
        }
        RoundType.SHORT_BREAK, RoundType.LONG_BREAK -> RoundType.WORK
    }

    /** 下一轮开始时番茄序号如何变化。 */
    fun nextRoundIndex(current: RoundType, roundIndex: Int): Int =
        if (current == RoundType.WORK) roundIndex + 1 else roundIndex
}
