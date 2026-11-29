package com.splode.pomotroid.reminder

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.splode.pomotroid.PomotroidApp
import com.splode.pomotroid.ui.screens.ReminderScreen
import com.splode.pomotroid.ui.theme.PomotroidTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        strong = intent.getBooleanExtra(ReminderScheduler.EXTRA_STRONG, true)
        popupCount = intent.getIntExtra(ReminderScheduler.EXTRA_POPUP_COUNT, 1)
        fullscreen = intent.getBooleanExtra("fullscreen", true)
        autoDismissSecs = intent.getIntExtra("auto_dismiss_secs", 0)
        intervalMins = intent.getIntExtra("interval_mins", 10)
        workEndedAt = intent.getLongExtra(ReminderScheduler.EXTRA_WORK_ENDED_AT, System.currentTimeMillis())
        val vibrate = intent.getBooleanExtra("vibrate", true)

        if (strong) {
            showOverLockScreen()
            if (vibrate) vibrate()
        }

        setContent {
            PomotroidTheme {
                ReminderScreen(
                    strong = strong,
                    popupCount = popupCount,
                    intervalMins = intervalMins,
                    autoDismissSecs = autoDismissSecs,
                    onStartNextWork = {
                        val app = applicationContext as? PomotroidApp
                        app?.timerEngine?.forceStartWork()
                        ReminderScheduler.cancel(this)
                        finish()
                    },
                    onDismiss = { finish() },
                    onSnooze = { hours ->
                        val app = applicationContext as? PomotroidApp
                        app?.appScope?.launch {
                            val until = System.currentTimeMillis() / 1000 + hours * 3600L
                            app.settingsStore.setLong("quiet_snooze_until", until)
                        }
                        ReminderScheduler.cancel(this)
                        finish()
                    },
                )
            }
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
