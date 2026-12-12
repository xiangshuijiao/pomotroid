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
import androidx.compose.runtime.LaunchedEffect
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
import com.splode.pomotroid.sync.OssSync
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
            ToggleRow(
                label = "倒计时表盘",
                description = "开启后进度弧从满到空；关闭则从空到满（正计时）",
                checked = settings.dialCountdown,
                onChange = { onBool("dial_countdown", it) },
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
                    label = "暂停提醒中开始新番茄",
                    description = "默认开启：确认 Top1 后从零开始；关闭则继续当前计时，不重复填写 Top1",
                    checked = settings.reminderPausedStartNewWork,
                    onChange = { onBool("reminder_paused_start_new_work", it) },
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
            }
        }

        Spacer(Modifier.height(20.dp))

        // ---------------- 静默时段（多段 + 法定工作日） ----------------
        SectionTitle("静默时段")
        QuietWindowsEditor(settings = settings, onString = onString)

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

        // ---------------- 腾讯云 COS 云同步 ----------------
        SectionTitle("腾讯云 COS 云同步")
        Group {
            ToggleRow(
                label = "启用云同步",
                description = "把番茄记录同步到自己的腾讯云 COS，多设备自动合并",
                checked = settings.syncEnabled,
                onChange = { onBool("sync_enabled", it) },
            )
            if (settings.syncEnabled) {
                TextFieldRow(
                    label = "SecretId",
                    value = settings.syncAccessKeyId,
                    placeholder = "AKID...",
                    onChange = { onString("sync_access_key_id", it) },
                )
                TextFieldRow(
                    label = "SecretKey",
                    value = settings.syncAccessKeySecret,
                    placeholder = "请输入 SecretKey",
                    onChange = { onString("sync_access_key_secret", it) },
                )
                TextFieldRow(
                    label = "Bucket",
                    value = settings.syncBucket,
                    placeholder = "pomotroid-1250000000",
                    onChange = { onString("sync_bucket", it) },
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

        CollapsibleSection(title = "Jira / Tempo", subtitle = "个人 Token、固定30分钟工时及严格开始模式") {
            TempoSettingsSection()
        }
        Spacer(Modifier.height(20.dp))

        // ---------------- 权限与后台运行（折叠） ----------------
        CollapsibleSection(
            title = "权限与后台运行",
            subtitle = "后台计时、锁屏强提醒、开机自启动",
        ) {
            PermissionsSection()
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
internal fun Group(content: @Composable () -> Unit) {
    val c = themeColors
    Card(
        colors = CardDefaults.cardColors(containerColor = c.foreground.copy(alpha = 0.04f)),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) { content() }
    }
}

/** 可折叠分组：默认收起，点标题展开。用于把权限清单缩略进设置页。 */
@Composable
private fun CollapsibleSection(
    title: String,
    subtitle: String,
    initiallyExpanded: Boolean = false,
    content: @Composable () -> Unit,
) {
    val c = themeColors
    var expanded by remember { mutableStateOf(initiallyExpanded) }

    Column {
        SectionTitle(title)
        Card(
            colors = CardDefaults.cardColors(containerColor = c.foreground.copy(alpha = 0.04f)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { expanded = !expanded }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(title, fontSize = 14.sp, color = c.foreground)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            subtitle,
                            fontSize = 11.sp,
                            color = c.foreground.copy(alpha = 0.5f),
                        )
                    }
                    Text(
                        text = if (expanded) "收起" else "展开",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.focusRound,
                    )
                }
                if (expanded) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        content()
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

@Composable
internal fun ToggleRow(
    label: String,
    description: String? = null,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean = true,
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
            enabled = enabled,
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

/**
 * 静默时段编辑器：多段配置 + 法定工作日区分 + 临时跳过。
 */
@Composable
private fun QuietWindowsEditor(
    settings: Settings,
    onString: (String, String) -> Unit,
) {
    val c = themeColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var workday by remember { mutableStateOf<Boolean?>(null) }
    var snoozeRemaining by remember { mutableStateOf(0L) }

    LaunchedEffect(Unit) {
        val info = com.splode.pomotroid.workday.Workday.isWorkday(
            context,
            com.splode.pomotroid.workday.Workday.todayString(),
        )
        workday = info.isWorkday
    }

    LaunchedEffect(settings.quietSnoozeUntil) {
        while (true) {
            val now = System.currentTimeMillis() / 1000
            snoozeRemaining = (settings.quietSnoozeUntil - now).coerceAtLeast(0)
            if (snoozeRemaining <= 0) break
            kotlinx.coroutines.delay(30_000)
        }
    }

    fun persist(list: List<com.splode.pomotroid.settings.QuietWindow>) {
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        val raw = json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(
                com.splode.pomotroid.settings.QuietWindow.serializer()
            ),
            list,
        )
        onString("quiet_windows", raw)
    }

    Group {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("静默时段", fontSize = 14.sp, color = c.foreground)
                workday?.let {
                    Text(
                        text = if (it) "今天是法定工作日" else "今天是法定休息日",
                        fontSize = 10.sp,
                        color = if (it) c.focusRound else c.shortRound,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "静默时段内不弹强提醒。可配置多段，并区分法定工作日与休息日（已对齐中国调休）。",
                fontSize = 10.sp,
                color = c.foreground.copy(alpha = 0.45f),
            )
            Spacer(Modifier.height(12.dp))

            settings.quietWindows.forEachIndexed { i, w ->
                QuietWindowRow(
                    window = w,
                    onChange = { updated ->
                        persist(settings.quietWindows.toMutableList().also { it[i] = updated })
                    },
                    onDelete = {
                        persist(settings.quietWindows.filterIndexed { idx, _ -> idx != i })
                    },
                )
                Spacer(Modifier.height(8.dp))
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.foreground.copy(alpha = 0.06f))
                    .clickable {
                        persist(
                            settings.quietWindows + com.splode.pomotroid.settings.QuietWindow()
                        )
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text("+ 添加静默时段", fontSize = 12.sp, color = c.foreground.copy(alpha = 0.7f))
            }

            Spacer(Modifier.height(16.dp))
            Text("临时跳过提醒", fontSize = 13.sp, color = c.foreground)
            Spacer(Modifier.height(6.dp))

            if (snoozeRemaining > 0) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "已跳过，剩余 ${snoozeRemaining / 3600} 小时 ${(snoozeRemaining % 3600) / 60} 分钟",
                        fontSize = 11.sp,
                        color = c.focusRound,
                    )
                    Spacer(Modifier.width(10.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(c.foreground.copy(alpha = 0.1f))
                            .clickable {
                                scope.launch {
                                    val app = context.applicationContext as com.splode.pomotroid.PomotroidApp
                                    app.settingsStore.setLong("quiet_snooze_until", 0L)
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text("取消", fontSize = 11.sp, color = c.foreground)
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1, 3, 5, 12, 24).forEach { h ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(c.foreground.copy(alpha = 0.08f))
                                .clickable {
                                    scope.launch {
                                        val app = context.applicationContext as com.splode.pomotroid.PomotroidApp
                                        val until = System.currentTimeMillis() / 1000 + h * 3600L
                                        app.settingsStore.setLong("quiet_snooze_until", until)
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text("${h}h", fontSize = 12.sp, color = c.foreground)
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "最长 24 小时，到期自动恢复提醒。",
                    fontSize = 10.sp,
                    color = c.foreground.copy(alpha = 0.4f),
                )
            }
        }
    }
}

@Composable
private fun QuietWindowRow(
    window: com.splode.pomotroid.settings.QuietWindow,
    onChange: (com.splode.pomotroid.settings.QuietWindow) -> Unit,
    onDelete: () -> Unit,
) {
    val c = themeColors
    val context = LocalContext.current

    fun pick(currentMin: Int, onPick: (Int) -> Unit) {
        // 强制 24 小时制：is24HourView = true，不跟随系统区域设置
        android.app.TimePickerDialog(
            context,
            { _, h, m -> onPick(h * 60 + m) },
            currentMin / 60,
            currentMin % 60,
            true,
        ).show()
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(c.foreground.copy(alpha = 0.06f))
                .clickable { pick(window.startMin) { onChange(window.copy(startMin = it)) } }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text(
                text = "%02d:%02d".format(window.startMin / 60, window.startMin % 60),
                fontSize = 12.sp,
                color = c.foreground,
            )
        }
        Text("→", fontSize = 11.sp, color = c.foreground.copy(alpha = 0.4f))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(c.foreground.copy(alpha = 0.06f))
                .clickable { pick(window.endMin) { onChange(window.copy(endMin = it)) } }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text(
                text = "%02d:%02d".format(window.endMin / 60, window.endMin % 60),
                fontSize = 12.sp,
                color = c.foreground,
            )
        }
        Spacer(Modifier.weight(1f))
        // 生效日循环切换
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(c.focusRound.copy(alpha = 0.12f))
                .clickable {
                    val next = when (window.scope) {
                        com.splode.pomotroid.settings.QuietDayScope.EVERY_DAY ->
                            com.splode.pomotroid.settings.QuietDayScope.WORKDAY
                        com.splode.pomotroid.settings.QuietDayScope.WORKDAY ->
                            com.splode.pomotroid.settings.QuietDayScope.REST_DAY
                        com.splode.pomotroid.settings.QuietDayScope.REST_DAY ->
                            com.splode.pomotroid.settings.QuietDayScope.EVERY_DAY
                    }
                    onChange(window.copy(scope = next))
                }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text(
                text = when (window.scope) {
                    com.splode.pomotroid.settings.QuietDayScope.EVERY_DAY -> "每天"
                    com.splode.pomotroid.settings.QuietDayScope.WORKDAY -> "工作日"
                    com.splode.pomotroid.settings.QuietDayScope.REST_DAY -> "休息日"
                },
                fontSize = 10.sp,
                color = c.focusRound,
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(c.foreground.copy(alpha = 0.08f))
                .clickable(onClick = onDelete)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text("×", fontSize = 12.sp, color = c.foreground.copy(alpha = 0.6f))
        }
    }
}

@Composable
internal fun TextFieldRow(    label: String,
    value: String,
    placeholder: String,
    onChange: (String) -> Unit,
    enabled: Boolean = true,
    secret: Boolean = false,
) {
    val c = themeColors
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(label, fontSize = 14.sp, color = c.foreground)
        Spacer(Modifier.height(6.dp))
        BasicTextField(
            value = value,
            enabled = enabled,
            visualTransformation = if (secret) androidx.compose.ui.text.input.PasswordVisualTransformation()
                else androidx.compose.ui.text.input.VisualTransformation.None,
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

    val cfg = OssSync.Config(
        accessKeyId = settings.syncAccessKeyId,
        accessKeySecret = settings.syncAccessKeySecret,
        bucket = settings.syncBucket,
        endpoint = settings.syncEndpoint,
        enabled = settings.syncEnabled,
        intervalMins = settings.syncIntervalMins,
    )

    fun run(block: suspend () -> OssSync.Result) {
        if (busy) return
        // 保存时就拦住注定失败的配置，别等同步失败再让用户猜
        cfg.configError?.let {
            status = "配置有问题：$it"
            return
        }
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
                run { OssSync.syncNow(context, cfg) }
            }
            SyncButton("仅拉取", enabled = !busy) {
                run { OssSync.pullOnly(context, cfg) }
            }
            SyncButton("仅推送", enabled = !busy) {
                run { OssSync.pushOnly(context, cfg) }
            }
        }
        status?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, fontSize = 11.sp, color = c.foreground.copy(alpha = 0.6f))
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "增量同步：每台设备只上传自己新增的记录，拉取前先读设备清单，" +
                "只有其他设备有更新时才下载。多设备数据自动并集合并，重复同步不会产生重复数据。",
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
