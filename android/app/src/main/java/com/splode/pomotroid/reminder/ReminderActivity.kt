package com.splode.pomotroid.reminder

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.splode.pomotroid.PomotroidApp
import com.splode.pomotroid.ui.screens.ReminderScreen
import com.splode.pomotroid.ui.theme.PomotroidTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 番茄结束强提醒的全屏界面。
 *
 * Android 没有「窗口置顶」概念，这里用全屏 Activity + 锁屏显示 + 点亮屏幕
 * 来达到「强提醒」效果：它会盖住当前正在用的 App，直到用户处理。
 */
class ReminderActivity : ComponentActivity() {

    private var popupCount by mutableIntStateOf(1)
    private var strong by mutableStateOf(true)
    private var fullscreen by mutableStateOf(true)
    private var autoDismissSecs by mutableIntStateOf(0)
    private var intervalMins by mutableIntStateOf(10)
    private var workEndedAt by mutableLongStateOf(0L)
    private var idle by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        strong = intent.getBooleanExtra(ReminderScheduler.EXTRA_STRONG, true)
        popupCount = intent.getIntExtra(ReminderScheduler.EXTRA_POPUP_COUNT, 1)
        fullscreen = intent.getBooleanExtra("fullscreen", true)
        autoDismissSecs = intent.getIntExtra("auto_dismiss_secs", 0)
        intervalMins = intent.getIntExtra("interval_mins", 10)
        workEndedAt = intent.getLongExtra(ReminderScheduler.EXTRA_WORK_ENDED_AT, System.currentTimeMillis())
        idle = intent.getBooleanExtra(ReminderScheduler.EXTRA_IDLE, false)
        val vibrate = intent.getBooleanExtra("vibrate", true)
        val app = applicationContext as PomotroidApp
        lifecycleScope.launch {
            app.timerEngine.state.collect { state ->
                if (state.isRunning && state.roundType == com.splode.pomotroid.timer.RoundType.WORK) {
                    sendToBackground()
                    finish()
                }
            }
        }

        if (strong) {
            showOverLockScreen()
            if (vibrate) vibrate()
        }

        setContent {
            val timerState by app.timerEngine.state.collectAsState()
            val settings by app.settingsStore.flow.collectAsState(initial = com.splode.pomotroid.settings.Settings())
            PomotroidTheme {
                ReminderScreen(
                    strong = strong,
                    popupCount = popupCount,
                    intervalMins = intervalMins,
                    autoDismissSecs = autoDismissSecs,
                    idle = idle,
                    resumeCurrent = timerState.isPaused && !settings.reminderPausedStartNewWork,
                    paused = timerState.isPaused,
                    onStartNextWork = {
                        val wasPaused = app.timerEngine.state.value.isPaused
                        app.timerEngine.forceStartWork()
                        val current = app.timerEngine.state.value
                        if (wasPaused && current.isRunning && current.roundType != com.splode.pomotroid.timer.RoundType.WORK) {
                            sendToBackground()
                            finish()
                        }
                    },
                    onDismiss = {
                        // 「稍后」= 先不管这场番茄，也要躲开界面去干活
                        sendToBackground()
                        finish()
                    },
                    onSnooze = { hours ->
                        // 顺序很重要：先落盘 quiet_snooze_until，再重排闹钟。
                        // 若异步写入，cancel/重排可能先跑完，下一轮触发时读到的
                        // 还是旧设置，实测表现为「已跳过 1h，10 分钟后照样弹窗」。
                        val until = System.currentTimeMillis() / 1000 + hours * 3600L
                        lifecycleScope.launch {
                            val app = applicationContext as? PomotroidApp
                            app?.settingsStore?.setLong("quiet_snooze_until", until)
                            val latest = app?.settingsStore?.flow?.first()
                            if (latest != null) {
                                // 保留提醒窗口期，只把下一次提醒推迟到静默结束后。
                                // 不能用 cancel()：那会关掉整个窗口期，
                                // 静默结束后就永远不再提醒了。
                                ReminderScheduler.rescheduleAfterSnooze(
                                    this@ReminderActivity,
                                    latest.copy(quietSnoozeUntil = until),
                                )
                            } else {
                                ReminderScheduler.cancel(this@ReminderActivity)
                            }
                            sendToBackground()
                            finish()
                        }
                    },
                )
            }
        }
    }

    /**
     * 把 App 整体退到后台，只保留悬浮球。
     *
     * 用户核心诉求：弹窗上点一次「开始工作 / 稍后 / 临时静默」之后就能直接
     * 专注自己的事，不需要再手动关掉主界面、设置页等。
     *
     * 注意不能用 `moveTaskToBack(true)`：`ReminderActivity` 是
     * `singleInstance`，独占一个 task，退它自己那个 task 只会把**主界面
     * 所在的 task** 顶到前台，用户照样看到主界面。必须发 HOME intent
     * 把整个 App 压到后台。
     *
     * 悬浮球未启用时也照样回桌面：此时提醒页是全屏置顶的，只 finish 的话
     * 主界面会立刻顶上来继续霸屏，用户还是得手动关。回桌面后用户从最近
     * 任务或桌面图标都能重新进入 App，不会丢入口。
     */
    private fun sendToBackground() {
        runCatching {
            val home = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(home)
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        popupCount = intent.getIntExtra(ReminderScheduler.EXTRA_POPUP_COUNT, popupCount)
        strong = intent.getBooleanExtra(ReminderScheduler.EXTRA_STRONG, strong)
        if (strong) {
            showOverLockScreen()
            vibrate()
        }
    }

    /** 在锁屏上显示并点亮屏幕，让提醒真正「跳出来」。 */
    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && km != null) {
            km.requestDismissKeyguard(this, null)
        }
    }

    private fun vibrate() {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        } ?: return

        val pattern = longArrayOf(0, 400, 200, 400, 200, 600)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(pattern, -1)
        }
    }
}
