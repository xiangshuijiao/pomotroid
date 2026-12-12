package com.splode.pomotroid.timer

import android.content.Context
import android.content.Intent
import android.util.Log
import com.splode.pomotroid.data.Db
import com.splode.pomotroid.reminder.ReminderScheduler
import com.splode.pomotroid.settings.Settings
import com.splode.pomotroid.settings.SettingsStore
import com.splode.pomotroid.tempo.TempoClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 计时器引擎。
 *
 * 用「开始时刻 + 累计暂停时长」推导已过秒数，而不是每秒自增，
 * 这样即使 tick 被系统延迟或进程短暂挂起，进度也不会漂移。
 */
class TimerEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val db: Db,
) {
    private val _state = MutableStateFlow(TimerState())
    val state: StateFlow<TimerState> = _state.asStateFlow()

    data class FocusTaskRequest(val forceWork: Boolean, var startedAt: Long? = null)
    private val _focusTaskRequest = MutableStateFlow<FocusTaskRequest?>(null)
    val focusTaskRequest: StateFlow<FocusTaskRequest?> = _focusTaskRequest.asStateFlow()

    private var settings: Settings = Settings()
    private var tickJob: Job? = null

    /** 本轮开始计时时的 SystemClock.elapsedRealtime()（毫秒）。 */
    private var runStartedAtMs: Long = 0
    /** 本轮之前累计的已过秒数（暂停时保存）。 */
    private var baseElapsedSecs: Int = 0
    /** 累计暂停时长（毫秒），用于从 elapsedRealtime 差值中扣除。 */
    private var pausedAccumMs: Long = 0
    private var pauseStartedAtMs: Long = 0

    private val completing = AtomicBoolean(false)
    private val confirmingFocus = AtomicBoolean(false)

    /** 一轮自然结束时的回调（由 Service 注入，用于触发强提醒）。 */
    var onRoundCompleted: ((finished: RoundType, next: RoundType) -> Unit)? = null

    fun updateSettings(s: Settings) {
        val prev = settings
        settings = s
        // 未开始计时时，时长变化立即反映到当前轮
        val st = _state.value
        if (!st.isRunning && !st.isPaused && st.elapsedSecs == 0) {
            val total = Sequence.durationFor(st.roundType, s)
            if (total != st.totalSecs) _state.value = st.copy(totalSecs = total)
        } else if (prev.timeWorkSecs != s.timeWorkSecs ||
            prev.timeShortBreakSecs != s.timeShortBreakSecs ||
            prev.timeLongBreakSecs != s.timeLongBreakSecs
        ) {
            // 运行中只更新总时长，不打断当前进度
            val total = Sequence.durationFor(st.roundType, s)
            if (total != st.totalSecs) _state.value = st.copy(totalSecs = total)
        }
    }

    /** 初始化到第一轮工作段（不自动开始）。 */
    fun initIdle() {
        val st = _state.value
        if (st.isRunning || st.isPaused) return
        val total = Sequence.durationFor(st.roundType, settings)
        _state.value = st.copy(
            totalSecs = total,
            elapsedSecs = 0,
            completedToday = refreshCompletedToday(),
        )
    }

    /** 计时是否正在跑（用于判断要不要进入空闲督促循环）。 */
    fun isRunning(): Boolean = _state.value.isRunning

    fun toggle() {
        val st = _state.value
        when {
            st.isRunning -> pause()
            st.isPaused -> resume()
            else -> start()
        }
    }

    /** 开始当前轮（若尚未开始则先落库）。 */
    fun start() {
        val st = _state.value
        if (st.isRunning) return
        if (st.isPaused) {
            resume()
            return
        }
        if (st.roundType == RoundType.WORK) {
            requestFocusTask(forceWork = false)
            return
        }
        startConfirmed()
    }

    private fun requestFocusTask(forceWork: Boolean) {
        if (_focusTaskRequest.value == null) {
            _focusTaskRequest.value = FocusTaskRequest(forceWork)
        }
        context.startActivity(Intent(context, FocusTaskActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }

    fun cancelFocusTask() {
        _focusTaskRequest.value = null
    }

    suspend fun confirmFocusTask(task: String, issue: String): String? {
        val normalized = task.trim()
        if (normalized.isEmpty()) {
            Log.w("TimerEngine", "Rejected empty Top1 task")
            throw IllegalArgumentException("请填写 Top1 要处理事项")
        }
        val jiraIssue = TempoClient.validateIssue(issue)
        check(confirmingFocus.compareAndSet(false, true)) { "正在提交专注工时，请等待" }
        try {
            val request = requireNotNull(_focusTaskRequest.value) { "没有等待确认的专注" }
            val st = _state.value
            require(request.forceWork || (!st.isRunning && !st.isPaused && st.roundType == RoundType.WORK)) {
                "计时状态已改变，请重新开始"
            }
            SettingsStore(context).setString("focus_top1", normalized)
            SettingsStore(context).setString("focus_jira_issue", jiraIssue)
            val client = TempoClient(context)
            val config = withContext(Dispatchers.IO) { client.loadConfig() }
            val hasJournal = withContext(Dispatchers.IO) { client.hasJournal() }
            val startedAt = if (hasJournal) request.startedAt ?: System.currentTimeMillis() / 1000
                else System.currentTimeMillis() / 1000
            request.startedAt = startedAt
            var warning: String? = null
            var worklogId: Long? = null
            if (config.enabled || config.requireSuccess) {
                try {
                    worklogId = client.submit(config, normalized, jiraIssue, startedAt,
                        Math.addExact(settings.timeWorkSecs, settings.timeShortBreakSecs))
                } catch (e: java.io.IOException) {
                    Log.w("TimerEngine", e.message ?: "Tempo submission failed")
                    if (!withContext(Dispatchers.IO) { client.hasJournal() }) request.startedAt = null
                    if (config.requireSuccess) throw e
                    warning = e.message ?: "Tempo 提交失败"
                } catch (e: IllegalArgumentException) {
                    Log.w("TimerEngine", e.message ?: "Tempo configuration invalid")
                    if (config.requireSuccess) throw e
                    warning = e.message ?: "Tempo 配置无效"
                }
            }
            require(_focusTaskRequest.value === request) { "专注请求已取消，请重新开始" }
            val current = _state.value
            require(request.forceWork || (!current.isRunning && !current.isPaused && current.roundType == RoundType.WORK)) {
                "计时状态已改变，请重新开始"
            }
            require(System.currentTimeMillis() / 1000 - startedAt < settings.timeWorkSecs) {
                "确认时间已超过专注时长，请取消并核对 Tempo 后重新开始"
            }
            if (request.forceWork) forceStartWorkConfirmed(startedAt) else startConfirmed(startedAt)
            _state.value = _state.value.copy(focusTask = normalized, focusIssue = jiraIssue)
            _focusTaskRequest.value = null
            if (worklogId != null) {
                try { withContext(Dispatchers.IO) { client.clearJournal() } }
                catch (e: java.io.IOException) {
                    Log.e("TimerEngine", "Failed to clear confirmed Tempo journal", e)
                    warning = "工时已提交且计时已开始，但提交锁清理失败，请在设置核对"
                }
            }
            return warning
        } finally { confirmingFocus.set(false) }
    }

    private fun startConfirmed(focusStartedAt: Long? = null) {
        val st = _state.value
        if (st.isRunning) return

        var sessionId = st.sessionId
        var startedAt = st.startedAtEpoch
        if (sessionId < 0) {
            startedAt = focusStartedAt ?: System.currentTimeMillis() / 1000
            sessionId = db.insertSession(startedAt, st.roundType.key, st.totalSecs)
        }

        if (st.roundType == RoundType.WORK) ReminderScheduler.cancel(context)
        runStartedAtMs = android.os.SystemClock.elapsedRealtime()
        pausedAccumMs = 0
        pauseStartedAtMs = 0
        baseElapsedSecs = if (focusStartedAt == null) st.elapsedSecs else
            (System.currentTimeMillis() / 1000 - focusStartedAt).coerceAtLeast(0)
                .coerceAtMost((st.totalSecs - 1).coerceAtLeast(0).toLong()).toInt()

        _state.value = st.copy(
            isRunning = true,
            isPaused = false,
            sessionId = sessionId,
            startedAtEpoch = startedAt,
            elapsedSecs = baseElapsedSecs,
        )
        startTicking()
    }

    fun pause() {
        val st = _state.value
        if (!st.isRunning) return
        val elapsed = computeElapsed()
        stopTicking()
        baseElapsedSecs = elapsed
        _state.value = st.copy(elapsedSecs = elapsed, isRunning = false, isPaused = true)
        ReminderScheduler.onTimerPaused(context, settings)
    }

    fun resume() {
        val st = _state.value
        if (!st.isPaused) return
        cancelFocusTask()
        ReminderScheduler.onTimerResumed(context, st.roundType)
        runStartedAtMs = android.os.SystemClock.elapsedRealtime()
        pausedAccumMs = 0
        pauseStartedAtMs = 0
        baseElapsedSecs = st.elapsedSecs
        _state.value = st.copy(isRunning = true, isPaused = false)
        startTicking()
    }

    /** 重置当前轮：丢弃未完成记录，回到本轮起点。 */
    fun reset() {
        cancelFocusTask()
        stopTicking()
        val st = _state.value
        if (st.sessionId >= 0) db.deleteSession(st.sessionId)
        val total = Sequence.durationFor(st.roundType, settings)
        _state.value = st.copy(
            elapsedSecs = 0,
            totalSecs = total,
            isRunning = false,
            isPaused = false,
            completedToday = refreshCompletedToday(),
            sessionId = -1,
            startedAtEpoch = 0,
        )
        baseElapsedSecs = 0
        ReminderScheduler.cancel(context)
        ReminderScheduler.startIdleLoop(context, settings)
    }

    /** 跳过当前轮：不计入统计，直接进入下一轮。 */
    fun skip() {
        cancelFocusTask()
        stopTicking()
        val st = _state.value
        if (st.sessionId >= 0) db.deleteSession(st.sessionId)
        val next = Sequence.next(st.roundType, st.roundIndex, settings)
        val nextIndex = Sequence.nextRoundIndex(st.roundType, st.roundIndex)
        val total = Sequence.durationFor(next, settings)
        _state.value = TimerState(
            roundType = next,
            totalSecs = total,
            elapsedSecs = 0,
            isRunning = false,
            isPaused = false,
            roundIndex = nextIndex,
            completedToday = refreshCompletedToday(),
            sessionId = -1,
            startedAtEpoch = 0,
        )
        baseElapsedSecs = 0
    }

    /**
     * 从提醒里直接开始下一个番茄。
     *
     * 与桌面版一致：休息可以自动开始，但工作段必须由用户显式触发，
     * 这里就是那个显式触发入口。
     */
    fun forceStartWork() {
        if (_state.value.isPaused && !settings.reminderPausedStartNewWork) {
            resume()
            return
        }
        requestFocusTask(forceWork = true)
    }

    private fun forceStartWorkConfirmed(focusStartedAt: Long) {
        stopTicking()
        val st = _state.value
        if (st.sessionId >= 0) db.deleteSession(st.sessionId)
        val total = Sequence.durationFor(RoundType.WORK, settings)
        _state.value = TimerState(
            roundType = RoundType.WORK,
            totalSecs = total,
            elapsedSecs = 0,
            isRunning = false,
            isPaused = false,
            roundIndex = st.roundIndex,
            completedToday = refreshCompletedToday(),
            sessionId = -1,
            startedAtEpoch = 0,
        )
        baseElapsedSecs = 0
        startConfirmed(focusStartedAt)
    }

    /** 进程重建后恢复运行中的计时（Service 重启时调用）。 */
    fun restoreIfRunning() {
        val st = _state.value
        if (st.isRunning) startTicking()
    }

    // ---------------------------------------------------------------------

    private fun computeElapsed(): Int {
        val st = _state.value
        if (!st.isRunning) return st.elapsedSecs
        val now = android.os.SystemClock.elapsedRealtime()
        val deltaMs = (now - runStartedAtMs - pausedAccumMs).coerceAtLeast(0)
        return (baseElapsedSecs + deltaMs / 1000).toInt()
    }

    private fun startTicking() {
        tickJob?.cancel()
        tickJob = scope.launch {
            while (true) {
                delay(250)
                val st = _state.value
                if (!st.isRunning) break
                val elapsed = computeElapsed()
                if (elapsed >= st.totalSecs) {
                    _state.value = st.copy(elapsedSecs = st.totalSecs)
                    completeRound()
                    break
                }
                if (elapsed != st.elapsedSecs) {
                    _state.value = st.copy(elapsedSecs = elapsed)
                }
            }
        }
    }

    private fun stopTicking() {
        tickJob?.cancel()
        tickJob = null
    }

    private fun completeRound() {
        if (!completing.compareAndSet(false, true)) return
        try {
            stopTicking()
            val st = _state.value
            if (st.sessionId >= 0) {
                db.completeSession(st.sessionId, System.currentTimeMillis() / 1000)
            }

            val finished = st.roundType
            val next = Sequence.next(finished, st.roundIndex, settings)
            val nextIndex = Sequence.nextRoundIndex(finished, st.roundIndex)
            val total = Sequence.durationFor(next, settings)

            _state.value = TimerState(
                roundType = next,
                totalSecs = total,
                elapsedSecs = 0,
                isRunning = false,
                isPaused = false,
                roundIndex = nextIndex,
                completedToday = refreshCompletedToday(),
                sessionId = -1,
                startedAtEpoch = 0,
            )
            baseElapsedSecs = 0

            onRoundCompleted?.invoke(finished, next)

            // 休息可以自动开始；工作段永远等用户手动点。
            if (finished == RoundType.WORK && next != RoundType.WORK && settings.autoStartBreak) {
                start()
            }
        } finally {
            completing.set(false)
        }
    }

    /** 从数据库读取今天真实完成的番茄数（跳过/重置不计入）。 */
    private fun refreshCompletedToday(): Int = runCatching { db.today().rounds }.getOrDefault(0)

    /** 刷新「今日已完成」计数，供界面在切页/恢复时同步。 */
    fun refreshCompletedCount() {
        val st = _state.value
        val n = refreshCompletedToday()
        if (n != st.completedToday) _state.value = st.copy(completedToday = n)
    }
}
