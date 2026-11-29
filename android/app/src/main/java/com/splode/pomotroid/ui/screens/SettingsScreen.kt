package com.splode.pomotroid.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.splode.pomotroid.settings.Settings
import com.splode.pomotroid.sync.GitHubSync
import com.splode.pomotroid.ui.theme.themeColors
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    settings: Settings,
    onInt: (String, Int) -> Unit,
    onBool: (String, Boolean) -> Unit,
    onString: (String, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = themeColors

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
    ) {
        Text("设置", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = c.foreground)
        Spacer(Modifier.height(20.dp))

        // ---------------- 计时 ----------------
        SectionTitle("计时")
        Group {
            SliderRow(
                label = "专注时长",
                value = settings.timeWorkSecs / 60,
                range = 1f..90f,
                unit = "分钟",
                onChange = { onInt("time_work_secs", it * 60) },
            )
            SliderRow(
                label = "短休息",
                value = settings.timeShortBreakSecs / 60,
                range = 1f..30f,
                unit = "分钟",
                onChange = { onInt("time_short_break_secs", it * 60) },
            )
            SliderRow(
                label = "长休息",
                value = settings.timeLongBreakSecs / 60,
                range = 5f..60f,
                unit = "分钟",
                onChange = { onInt("time_long_break_secs", it * 60) },
            )
            SliderRow(
                label = "长休息间隔",
                value = settings.workRounds,
                range = 2f..8f,
                unit = "个番茄",
                onChange = { onInt("work_rounds", it) },
            )
            ToggleRow(
                label = "休息自动开始",
                description = "番茄结束后自动开始休息",
                checked = settings.autoStartBreak,
                onChange = { onBool("auto_start_break", it) },
            )
            ToggleRow(
                label = "启用短休息",
                checked = settings.shortBreaksEnabled,
                onChange = { onBool("short_breaks_enabled", it) },
            )
            ToggleRow(
                label = "启用长休息",
                checked = settings.longBreaksEnabled,
                onChange = { onBool("long_breaks_enabled", it) },
            )
        }

        Spacer(Modifier.height(20.dp))

        // ---------------- 强提醒 ----------------
        SectionTitle("番茄结束强提醒")
        Group {
            ToggleRow(
                label = "启用强提醒",
                description = "番茄结束后全屏提醒你开始下一个",
                checked = settings.reminderEnabled,
                onChange = { onBool("reminder_enabled", it) },
            )
            if (settings.reminderEnabled) {
                SliderRow(
                    label = "重复提醒间隔",
                    value = settings.reminderIntervalMins,
                    range = 1f..60f,
                    unit = "分钟",
                    onChange = { onInt("reminder_interval_mins", it) },
                )
                ToggleRow(
                    label = "刚结束时用重提醒",
                    description = "关闭则刚结束时只轻提醒，之后仍会强提醒",
                    checked = settings.reminderInitialStrong,
                    onChange = { onBool("reminder_initial_strong", it) },
                )
                ToggleRow(
                    label = "全屏显示",
                    checked = settings.reminderFullscreen,
                    onChange = { onBool("reminder_fullscreen", it) },
                )
                ToggleRow(
                    label = "震动",
                    checked = settings.reminderVibrate,
                    onChange = { onBool("reminder_vibrate", it) },
                )
                ToggleRow(
                    label = "轻提醒自动收起",
                    description = "仅对轻提醒生效，重提醒永不自动收起",
                    checked = settings.reminderAutoDismiss,
                    onChange = { onBool("reminder_auto_dismiss", it) },
                )
                if (settings.reminderAutoDismiss) {
                    SliderRow(
                        label = "自动收起时长",
                        value = settings.reminderAutoDismissSecs,
                        range = 3f..60f,
                        unit = "秒",
                        onChange = { onInt("reminder_auto_dismiss_secs", it) },
                    )
                }
                ToggleRow(
                    label = "静默时段",
                    description = "该时间段内不弹强提醒，避免睡觉时被打扰",
                    checked = settings.quietHoursEnabled,
                    onChange = { onBool("quiet_hours_enabled", it) },
                )
                if (settings.quietHoursEnabled) {
                    SliderRow(
                        label = "静默开始",
                        value = settings.quietStartHour,
                        range = 0f..23f,
                        unit = "点",
                        onChange = { onInt("quiet_start_hour", it) },
                    )
                    SliderRow(
                        label = "静默结束",
                        value = settings.quietEndHour,
                        range = 0f..23f,
                        unit = "点",
                        onChange = { onInt("quiet_end_hour", it) },
                    )
                }
            }
        }

        Spacer(Modifier.height(20.dp))

        // ---------------- 悬浮球 ----------------
        SectionTitle("悬浮球")
        Group {
            ToggleRow(
                label = "启用悬浮球",
                description = "在其他应用上层显示计时进度（需授权）",
                checked = settings.floatingBallEnabled,
                onChange = { onBool("floating_ball_enabled", it) },
            )
            if (settings.floatingBallEnabled) {
                SliderRow(
                    label = "不透明度",
                    value = settings.floatingBallOpacity,
                    range = 20f..100f,
                    unit = "%",
                    onChange = { onInt("floating_ball_opacity", it) },
                )
                SliderRow(
                    label = "尺寸",
                    value = settings.floatingBallSize,
                    range = 72f..200f,
                    unit = "dp",
                    onChange = { onInt("floating_ball_size", it) },
                )
            }
        }

        Spacer(Modifier.height(20.dp))

        // ---------------- GitHub 云同步 ----------------
        SectionTitle("GitHub 云同步")
        Group {
            ToggleRow(
                label = "启用云同步",
                description = "把番茄记录提交到自己的 GitHub 仓库，多设备共享",
                checked = settings.syncEnabled,
                onChange = { onBool("sync_enabled", it) },
            )
            if (settings.syncEnabled) {
                TextFieldRow(
                    label = "仓库",
                    value = settings.syncRepo,
                    placeholder = "owner/repo",
                    onChange = { onString("sync_repo", it) },
                )
                TextFieldRow(
                    label = "分支",
                    value = settings.syncBranch,
                    placeholder = "main",
                    onChange = { onString("sync_branch", it) },
                )
                TextFieldRow(
                    label = "Token",
                    value = settings.syncToken,
                    placeholder = "ghp_...",
                    onChange = { onString("sync_token", it) },
                )
                SliderRow(
                    label = "自动同步间隔",
                    value = settings.syncIntervalMins,
                    range = 5f..120f,
                    unit = "分钟",
                    onChange = { onInt("sync_interval_mins", it) },
                )
                SyncActions(settings = settings)
            }
        }

        Spacer(Modifier.height(20.dp))

        // ---------------- 外观 ----------------
        SectionTitle("外观")
        Group {
            ThemeRow(
                current = if (settings.themeMode == "dark") settings.themeDark else settings.themeLight,
                isDarkMode = settings.themeMode == "dark",
                onToggleMode = {
                    onString("theme_mode", if (settings.themeMode == "dark") "light" else "dark")
                },
                onPick = { name ->
                    if (settings.themeMode == "dark") onString("theme_dark", name)
                    else onString("theme_light", name)
                },
            )
        }

        Spacer(Modifier.height(40.dp))
    }
}

@Composable
private fun SectionTitle(text: String) {
    val c = themeColors
    Text(
        text = text,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
        color = c.foreground.copy(alpha = 0.45f),
        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
    )
}

@Composable
private fun Group(content: @Composable () -> Unit) {
    val c = themeColors
    Card(
        colors = CardDefaults.cardColors(containerColor = c.foreground.copy(alpha = 0.04f)),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) { content() }
    }
}

@Composable
private fun ToggleRow(
    label: String,
    description: String? = null,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val c = themeColors
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, fontSize = 14.sp, color = c.foreground)
            if (description != null) {
                Spacer(Modifier.height(2.dp))
                Text(description, fontSize = 11.sp, color = c.foreground.copy(alpha = 0.45f))
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = c.background,
                checkedTrackColor = c.focusRound,
            ),
        )
    }
}

@Composable
private fun SliderRow(
    label: String,
    value: Int,
    range: ClosedFloatingPointRange<Float>,
    unit: String,
    onChange: (Int) -> Unit,
) {
    val c = themeColors
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, fontSize = 14.sp, color = c.foreground)
            Text("$value $unit", fontSize = 13.sp, color = c.focusRound, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value.toFloat().coerceIn(range),
            onValueChange = { onChange(it.roundToInt()) },
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = c.focusRound,
                activeTrackColor = c.focusRound,
                inactiveTrackColor = c.foreground.copy(alpha = 0.12f),
            ),
        )
    }
}

@Composable
private fun TextFieldRow(
    label: String,
    value: String,
    placeholder: String,
    onChange: (String) -> Unit,
) {
    val c = themeColors
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(label, fontSize = 14.sp, color = c.foreground)
        Spacer(Modifier.height(6.dp))
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = TextStyle(fontSize = 13.sp, color = c.foreground),
            cursorBrush = SolidColor(c.focusRound),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(c.foreground.copy(alpha = 0.06f))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) {
                        Text(placeholder, fontSize = 13.sp, color = c.foreground.copy(alpha = 0.35f))
                    }
                    inner()
                }
            },
        )
    }
}

@Composable
private fun SyncActions(settings: Settings) {
    val c = themeColors
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }

    val cfg = GitHubSync.Config(
        token = settings.syncToken,
        repo = settings.syncRepo,
        branch = settings.syncBranch.ifBlank { "main" },
    )

    fun run(block: suspend () -> GitHubSync.Result) {
        if (busy) return
        busy = true
        status = "同步中…"
        scope.launch {
            status = try {
                block().message
            } catch (e: Exception) {
                "失败：${e.message ?: e.javaClass.simpleName}"
            }
            busy = false
        }
    }

    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SyncButton("立即同步", primary = true, enabled = !busy) {
                run { GitHubSync.syncNow(context, cfg) }
            }
            SyncButton("仅拉取", enabled = !busy) {
                run { GitHubSync.pullOnly(context, cfg) }
            }
            SyncButton("仅推送", enabled = !busy) {
                run { GitHubSync.pushOnly(context, cfg) }
            }
        }
        status?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, fontSize = 11.sp, color = c.foreground.copy(alpha = 0.6f))
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "数据以 JSON 提交到仓库根目录的 pomotroid-sync.json。同步采用「并集合并」，" +
                "多设备各自记录都会保留，重复同步不会产生重复数据。Token 需要 repo 权限。",
            fontSize = 10.sp,
            color = c.foreground.copy(alpha = 0.4f),
        )
    }
}

@Composable
private fun RowScope.SyncButton(
    text: String,
    primary: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val c = themeColors
    Box(
        modifier = Modifier
            .weight(1f)
            .height(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                when {
                    !enabled -> c.foreground.copy(alpha = 0.06f)
                    primary -> c.focusRound
                    else -> c.foreground.copy(alpha = 0.08f)
                }
            )
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            fontWeight = if (primary) FontWeight.Medium else FontWeight.Normal,
            color = when {
                !enabled -> c.foreground.copy(alpha = 0.3f)
                primary -> c.background
                else -> c.foreground.copy(alpha = 0.75f)
            },
        )
    }
}

@Composable
private fun ThemeRow(
    current: String,
    isDarkMode: Boolean,
    onToggleMode: () -> Unit,
    onPick: (String) -> Unit,
) {
    val c = themeColors
    val names = listOf("Pomotroid Light", "Pomotroid", "Nord", "Gruvbox", "Solarized Light")
    Column(modifier = Modifier.padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("主题", fontSize = 14.sp, color = c.foreground)
            Text(
                text = if (isDarkMode) "深色" else "浅色",
                fontSize = 13.sp,
                color = c.focusRound,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.focusRound.copy(alpha = 0.12f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            names.forEach { name ->
                val selected = name == current
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (selected) c.focusRound.copy(alpha = 0.18f)
                            else c.foreground.copy(alpha = 0.06f)
                        )
                        .clickable { onPick(name) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = name.split(" ").first(),
                        fontSize = 10.sp,
                        color = if (selected) c.focusRound else c.foreground.copy(alpha = 0.6f),
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            names.forEach { name ->
                val selected = name == current
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(if (selected) c.focusRound else c.foreground.copy(alpha = 0.08f))
                )
            }
        }
    }
}
