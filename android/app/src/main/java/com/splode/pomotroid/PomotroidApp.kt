package com.splode.pomotroid

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.splode.pomotroid.data.Db
import com.splode.pomotroid.reminder.ReminderScheduler
import com.splode.pomotroid.settings.Settings
import com.splode.pomotroid.settings.SettingsStore
import com.splode.pomotroid.sync.OssSync
import com.splode.pomotroid.timer.TimerEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class PomotroidApp : Application() {

    lateinit var db: Db
        private set
    lateinit var settingsStore: SettingsStore
        private set
    lateinit var timerEngine: TimerEngine
        private set

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        instance = this
        db = Db(this)
        // 上次进程被强杀时留下的未完成记录已无法再标记完成，启动时清掉
        db.cleanupOrphans()
        settingsStore = SettingsStore(this)
        timerEngine = TimerEngine(this, appScope, db)

        createNotificationChannels()

        appScope.launch {
            settingsStore.flow.collect { s ->
                _settings.value = s
                timerEngine.updateSettings(s)
                // 强提醒相关设置变化后重新评估空闲督促循环：
                // 关掉强提醒要停掉循环，改间隔要按新间隔走，改静默时段要重新判断。
                ReminderScheduler.refreshIdleLoop(
                    this@PomotroidApp,
                    s,
                    timerRunning = timerEngine.isRunning(),
                )
            }
        }
        timerEngine.initIdle()
        startSyncLoop()

        // 启动即进入空闲督促循环：只要没在计时、也不在静默时段，
        // 就应该被定期督促开始工作，而不是必须等一个番茄自然结束。
        // 延迟几秒，让工作日缓存先填好（静默时段判断依赖它）。
        appScope.launch {
            kotlinx.coroutines.delay(5_000)
            ReminderScheduler.refreshIdleLoop(
                this@PomotroidApp,
                _settings.value,
                timerRunning = timerEngine.isRunning(),
            )
        }
    }

    /**
     * 云同步轮询：启动后同步一次，之后按配置间隔检查。
     *
     * `syncIfChanged` 会先 HEAD manifest 比对 ETag、再比对本地指纹，
     * 两边都没变化时零传输，因此轮询本身几乎不产生流量。
     */
    private fun startSyncLoop() {
        appScope.launch {
            kotlinx.coroutines.delay(5_000)
            while (true) {
                val s = _settings.value
                if (s.syncEnabled) {
                    runCatching {
                        OssSync.syncIfChanged(
                            this@PomotroidApp,
                            OssSync.Config(
                                accessKeyId = s.syncAccessKeyId,
                                accessKeySecret = s.syncAccessKeySecret,
                                bucket = s.syncBucket,
                                endpoint = s.syncEndpoint,
                                enabled = s.syncEnabled,
                                intervalMins = s.syncIntervalMins,
                            ),
                        )
                    }
                }
                kotlinx.coroutines.delay((s.syncIntervalMins.coerceAtLeast(1)) * 60_000L)
            }
        }
    }

    companion object {
        lateinit var instance: PomotroidApp
            private set

        const val CHANNEL_TIMER = "timer"
        const val CHANNEL_REMINDER = "reminder"
        const val CHANNEL_FLOATING = "floating"
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return

        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_TIMER, "计时器", NotificationManager.IMPORTANCE_LOW).apply {
                description = "显示当前番茄剩余时间"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_REMINDER, "番茄结束提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "番茄结束后提醒你开始下一个"
                enableVibration(true)
                setBypassDnd(true)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_FLOATING, "悬浮球", NotificationManager.IMPORTANCE_MIN).apply {
                description = "保持悬浮球在后台运行"
                setShowBadge(false)
            }
        )
    }
}
