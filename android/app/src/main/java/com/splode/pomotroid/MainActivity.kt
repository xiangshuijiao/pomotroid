package com.splode.pomotroid

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.splode.pomotroid.data.Db
import com.splode.pomotroid.floating.FloatingBallService
import com.splode.pomotroid.reminder.ReminderScheduler
import com.splode.pomotroid.settings.Settings
import com.splode.pomotroid.timer.TimerService
import com.splode.pomotroid.ui.screens.SettingsScreen
import com.splode.pomotroid.ui.screens.StatsScreen
import com.splode.pomotroid.ui.screens.TimerScreen
import com.splode.pomotroid.ui.theme.PomotroidTheme
import com.splode.pomotroid.ui.theme.Themes
import com.splode.pomotroid.ui.theme.themeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 悬浮球菜单再次点击「历史统计/设置」时，Activity 已存在，
        // 需要把新的页签请求重新写回去（通过 recreate 最简单可靠）。
        if (intent.hasExtra(EXTRA_OPEN_TAB)) recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = applicationContext as PomotroidApp
        TimerService.start(this)
        requestNotificationPermission()

        var requestedTab by mutableIntStateOf(intent.getIntExtra(EXTRA_OPEN_TAB, -1))

        setContent {
            val settings by app.settings.collectAsState()
            val timerState by app.timerEngine.state.collectAsState()

            val spec = remember(settings.themeMode, settings.themeLight, settings.themeDark) {
                if (settings.themeMode == "dark") Themes.byName(settings.themeDark)
                else Themes.byName(settings.themeLight)
            }

            PomotroidTheme(spec = spec) {
                MainScaffold(
                    settings = settings,
                    timerState = timerState,
                    initialTab = requestedTab,
                    onTabConsumed = { requestedTab = -1 },
                    onToggle = {
                        app.timerEngine.toggle()
                        // 开始/恢复计时后用户已经在干活，结束督促循环；
                        // 暂停时重新进入循环（暂停等于没在专注）。
                        if (app.timerEngine.isRunning()) {
                            ReminderScheduler.cancel(this)
                        } else {
                            ReminderScheduler.refreshIdleLoop(
                                this,
                                settings,
                                timerRunning = false,
                            )
                        }
                    },
                    onReset = {
                        app.timerEngine.reset()
                        ReminderScheduler.cancel(this)
                    },
                    onSkip = { app.timerEngine.skip() },
                    onInt = { k, v -> app.appScope.launch { app.settingsStore.setInt(k, v) } },
                    onBool = { k, v -> app.appScope.launch { app.settingsStore.setBool(k, v) } },
                    onString = { k, v -> app.appScope.launch { app.settingsStore.setString(k, v) } },
                )
            }

            // 悬浮球开关联动
            LaunchedEffect(settings.floatingBallEnabled) {
                if (settings.floatingBallEnabled) {
                    if (canDrawOverlays()) FloatingBallService.start(this@MainActivity)
                } else {
                    FloatingBallService.stop(this@MainActivity)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val app = applicationContext as PomotroidApp
        if (app.settings.value.floatingBallEnabled && canDrawOverlays()) {
            FloatingBallService.start(this)
        }
    }

    private fun canDrawOverlays(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) AndroidSettings.canDrawOverlays(this) else true

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    companion object {
        /** 打开 App 时直接切到指定页签（0=计时 1=统计 2=设置）。 */
        const val EXTRA_OPEN_TAB = "open_tab"
        const val TAB_TIMER = 0
        const val TAB_STATS = 1
        const val TAB_SETTINGS = 2
    }
}

@Composable
private fun MainScaffold(
    settings: Settings,
    timerState: com.splode.pomotroid.timer.TimerState,
    initialTab: Int = -1,
    onTabConsumed: () -> Unit = {},
    onToggle: () -> Unit,
    onReset: () -> Unit,
    onSkip: () -> Unit,
    onInt: (String, Int) -> Unit,
    onBool: (String, Boolean) -> Unit,
    onString: (String, String) -> Unit,
) {
    val c = themeColors
    var tab by remember { mutableIntStateOf(0) }

    // 从悬浮球菜单/通知跳转过来的指定页签
    LaunchedEffect(initialTab) {
        if (initialTab in 0..2) {
            tab = initialTab
            onTabConsumed()
        }
    }
    val context = LocalContext.current
    val app = context.applicationContext as PomotroidApp
    val scope = rememberCoroutineScope()

    // 统计数据：切到统计页或计时结束时刷新
    var heatmap by remember { mutableStateOf<List<Db.HeatmapEntry>>(emptyList()) }
    var allTime by remember { mutableStateOf(Db.AllTime(0, 0, 0)) }
    var streak by remember { mutableStateOf(Db.Streak(0, 0)) }
    var today by remember { mutableStateOf(Db.TodayStat(0, 0, IntArray(24))) }

    LaunchedEffect(tab, timerState.roundType, timerState.isRunning) {
        if (tab == 1) {
            withContext(Dispatchers.IO) {
                heatmap = app.db.heatmap()
                allTime = app.db.allTime()
                streak = app.db.streak()
                today = app.db.today()
            }
        }
    }

    Scaffold(
        containerColor = c.background,
        bottomBar = {
            NavigationBar(containerColor = c.background) {
                NavItem("计时", Icons.Default.Timer, tab == 0) { tab = 0 }
                NavItem("统计", Icons.Default.BarChart, tab == 1) { tab = 1 }
                NavItem("设置", Icons.Default.Settings, tab == 2) { tab = 2 }
            }
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
                0 -> TimerScreen(
                    state = timerState,
                    countdown = settings.dialCountdown,
                    onToggle = onToggle,
                    onReset = onReset,
                    onSkip = onSkip,
                )
                1 -> StatsScreen(
                    heatmap = heatmap,
                    allTime = allTime,
                    streak = streak,
                    today = today,
                    db = app.db,
                )
                2 -> SettingsScreen(
                    settings = settings,
                    onInt = onInt,
                    onBool = onBool,
                    onString = onString,
                )
                else -> SettingsScreen(
                    settings = settings,
                    onInt = onInt,
                    onBool = onBool,
                    onString = onString,
                )
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.NavItem(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val c = themeColors
    NavigationBarItem(
        selected = selected,
        onClick = onClick,
        icon = { Icon(icon, label, modifier = Modifier.size(22.dp)) },
        label = { Text(label, fontSize = 11.sp) },
        colors = NavigationBarItemDefaults.colors(
            selectedIconColor = c.focusRound,
            selectedTextColor = c.focusRound,
            unselectedIconColor = c.foreground.copy(alpha = 0.45f),
            unselectedTextColor = c.foreground.copy(alpha = 0.45f),
            indicatorColor = c.focusRound.copy(alpha = 0.12f),
        ),
    )
}
