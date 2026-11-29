package com.splode.pomotroid.ui.screens

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.runtime.DisposableEffect
import com.splode.pomotroid.ui.theme.themeColors

/**
 * 权限引导页（独立页面版本，保留供需要时使用）。
 *
 * 番茄钟要在后台长期运行、锁屏也能强提醒，需要一串系统授权。
 * 这里逐项列出并给出「去授权」入口，用户能一眼看到还缺什么。
 */
@Composable
fun PermissionsScreen(modifier: Modifier = Modifier) {
    val c = themeColors
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
    ) {
        Text("权限与后台运行", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = c.foreground)
        Spacer(Modifier.height(6.dp))
        Text(
            "番茄钟需要在后台持续计时，并在番茄结束时全屏提醒你。请完成以下授权，否则提醒可能被系统拦截。",
            fontSize = 12.sp,
            color = c.foreground.copy(alpha = 0.55f),
        )
        Spacer(Modifier.height(20.dp))
        PermissionsSection()
        Spacer(Modifier.height(40.dp))
    }
}

/**
 * 权限清单（可嵌入设置页）。
 *
 * 从系统设置返回时自动刷新状态，因此用户授权完回来能立刻看到勾选。
 */
@Composable
fun PermissionsSection(modifier: Modifier = Modifier) {
    val c = themeColors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // 从系统设置返回时刷新状态
    var tick by remember { mutableStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) tick++
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val items = remember(tick) { buildPermissionItems(context) }
    val missing = items.count { !it.granted }

    Column(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (missing == 0) "全部已授权" else "还有 $missing 项待授权",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = if (missing == 0) c.shortRound else c.focusRound,
            )
        }
        Spacer(Modifier.height(10.dp))

        items.forEach { item ->
            PermissionRow(item)
            Spacer(Modifier.height(8.dp))
        }

        Spacer(Modifier.height(6.dp))
        Text(
            "提示：部分国产系统（MIUI / EMUI / ColorOS 等）还需要在「电池」或「应用启动管理」里" +
                "把本应用设为「允许后台活动 / 自启动」，否则系统仍可能杀掉后台进程。",
            fontSize = 11.sp,
            color = c.foreground.copy(alpha = 0.45f),
        )
    }
}

private data class PermissionItem(
    val title: String,
    val description: String,
    val granted: Boolean,
    val action: () -> Unit,
)

@Composable
private fun PermissionRow(item: PermissionItem) {
    val c = themeColors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.foreground.copy(alpha = 0.04f))
            .clickable(enabled = !item.granted) { item.action() }
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(
                    if (item.granted) c.shortRound.copy(alpha = 0.18f)
                    else c.focusRound.copy(alpha = 0.18f)
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (item.granted) Icons.Default.Check else Icons.Default.Warning,
                contentDescription = null,
                tint = if (item.granted) c.shortRound else c.focusRound,
                modifier = Modifier.size(16.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(item.title, fontSize = 14.sp, color = c.foreground)
            Spacer(Modifier.height(2.dp))
            Text(item.description, fontSize = 11.sp, color = c.foreground.copy(alpha = 0.5f))
        }
        if (!item.granted) {
            Spacer(Modifier.width(8.dp))
            Text(
                "去授权",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = c.focusRound,
            )
        }
    }
}

private fun buildPermissionItems(context: Context): List<PermissionItem> {
    val items = ArrayList<PermissionItem>()

    // 1. 通知权限
    val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    } else true
    items.add(
        PermissionItem(
            title = "通知权限",
            description = "在通知栏显示倒计时，并发送番茄结束提醒",
            granted = notifGranted,
            action = {
                runCatching {
                    context.startActivity(
                        Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
            },
        )
    )

    // 2. 精确闹钟
    val alarmGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        am?.canScheduleExactAlarms() ?: false
    } else true
    items.add(
        PermissionItem(
            title = "精确闹钟",
            description = "保证每隔 N 分钟的强提醒准时触发，不被系统延后",
            granted = alarmGranted,
            action = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching {
                        context.startActivity(
                            Intent(AndroidSettings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                                data = Uri.parse("package:${context.packageName}")
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                    }
                }
            },
        )
    )

    // 3. 悬浮窗
    val overlayGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        AndroidSettings.canDrawOverlays(context)
    } else true
    items.add(
        PermissionItem(
            title = "悬浮窗权限",
            description = "在其他应用上层显示悬浮球，随时看到剩余时间",
            granted = overlayGranted,
            action = {
                runCatching {
                    context.startActivity(
                        Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                            data = Uri.parse("package:${context.packageName}")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
            },
        )
    )

    // 4. 电池优化白名单
    val batteryGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    } else true
    items.add(
        PermissionItem(
            title = "后台运行（忽略电池优化）",
            description = "避免系统在息屏后杀掉计时进程，导致提醒失效",
            granted = batteryGranted,
            action = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    runCatching {
                        context.startActivity(
                            Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:${context.packageName}")
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                    }
                }
            },
        )
    )

    // 5. 全屏通知（Android 14+ 需要单独授权）
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
        val fsGranted = nm?.canUseFullScreenIntent() ?: false
        items.add(
            PermissionItem(
                title = "全屏通知",
                description = "锁屏时也能全屏弹出提醒，确保你看到",
                granted = fsGranted,
                action = {
                    runCatching {
                        context.startActivity(
                            Intent(AndroidSettings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                                data = Uri.parse("package:${context.packageName}")
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                    }
                },
            )
        )
    }

    // 6. 开机自启动（国产 ROM 普遍需要手动开启，系统没有统一 API 可查询）
    items.add(
        PermissionItem(
            title = "开机自启动",
            description = "重启手机后自动恢复计时与提醒（需在系统「自启动管理」中允许）",
            granted = false,
            action = {
                // 依次尝试各厂商的自启动管理页，全部失败则打开应用详情页
                val candidates = listOf(
                    // 小米 / Redmi
                    android.content.ComponentName(
                        "com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity",
                    ),
                    // 华为 / 荣耀
                    android.content.ComponentName(
                        "com.huawei.systemmanager",
                        "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                    ),
                    // OPPO / realme
                    android.content.ComponentName(
                        "com.coloros.safecenter",
                        "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                    ),
                    // vivo / iQOO
                    android.content.ComponentName(
                        "com.vivo.permissionmanager",
                        "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                    ),
                    // 魅族
                    android.content.ComponentName(
                        "com.meizu.safe",
                        "com.meizu.safe.permission.SmartBGActivity",
                    ),
                )
                var opened = false
                for (cn in candidates) {
                    val ok = runCatching {
                        context.startActivity(
                            Intent().apply {
                                component = cn
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                        true
                    }.getOrDefault(false)
                    if (ok) {
                        opened = true
                        break
                    }
                }
                if (!opened) {
                    runCatching {
                        context.startActivity(
                            Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.parse("package:${context.packageName}")
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                    }
                }
            },
        )
    )

    return items
}
