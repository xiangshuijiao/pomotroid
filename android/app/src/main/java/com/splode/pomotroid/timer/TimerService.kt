package com.splode.pomotroid.timer

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.splode.pomotroid.MainActivity
import com.splode.pomotroid.PomotroidApp
import com.splode.pomotroid.R
import com.splode.pomotroid.reminder.ReminderScheduler
import com.splode.pomotroid.sync.OssSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 前台服务：保证计时在后台/息屏时继续走，并在通知栏显示剩余时间。
 *
 * 番茄自然结束时在这里触发强提醒调度。
 */
class TimerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: PomotroidApp

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        app = applicationContext as PomotroidApp

        app.timerEngine.onRoundCompleted = { finished, _ ->
            val settings = app.settings.value
            if (finished == RoundType.WORK) {
                ReminderScheduler.onWorkCompleted(this, settings)
            }
            // 数据变更即触发云同步（增量，无变化时零传输）
            if (settings.syncEnabled) {
                scope.launch {
                    runCatching {
                        OssSync.syncIfChanged(
                            this@TimerService,
                            OssSync.Config(
                                accessKeyId = settings.syncAccessKeyId,
                                accessKeySecret = settings.syncAccessKeySecret,
                                bucket = settings.syncBucket,
                                endpoint = settings.syncEndpoint,
                                enabled = settings.syncEnabled,
                                intervalMins = settings.syncIntervalMins,
                            ),
                        )
                    }
                }
            }
        }

        startForegroundCompat(buildNotification(app.timerEngine.state.value))

        scope.launch {
            app.timerEngine.state.collectLatest { st ->
                val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
                nm.notify(NOTIF_ID, buildNotification(st))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        app.timerEngine.restoreIfRunning()
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun buildNotification(st: TimerState): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val label = when (st.roundType) {
            RoundType.WORK -> "专注"
            RoundType.SHORT_BREAK -> "短休息"
            RoundType.LONG_BREAK -> "长休息"
        }
        val mm = st.remainingSecs / 60
        val ss = st.remainingSecs % 60
        val time = "%02d:%02d".format(mm, ss)

        return NotificationCompat.Builder(this, PomotroidApp.CHANNEL_TIMER)
            .setContentTitle("$label · $time")
            .setContentText(if (st.isRunning) "计时中" else if (st.isPaused) "已暂停" else "等待开始")
            .setSmallIcon(R.drawable.ic_stat_timer)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val NOTIF_ID = 2001

        fun start(context: Context) {
            val i = Intent(context, TimerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TimerService::class.java))
        }
    }
}
