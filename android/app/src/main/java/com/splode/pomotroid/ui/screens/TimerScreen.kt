package com.splode.pomotroid.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.splode.pomotroid.timer.RoundType
import com.splode.pomotroid.timer.TimerState
import com.splode.pomotroid.ui.components.TimerRing
import com.splode.pomotroid.ui.theme.themeColors

@Composable
fun TimerScreen(
    state: TimerState,
    countdown: Boolean,
    onToggle: () -> Unit,
    onReset: () -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = themeColors
    val accent = when (state.roundType) {
        RoundType.WORK -> c.focusRound
        RoundType.SHORT_BREAK -> c.shortRound
        RoundType.LONG_BREAK -> c.longRound
    }
    val label = when (state.roundType) {
        RoundType.WORK -> "专注"
        RoundType.SHORT_BREAK -> "短休息"
        RoundType.LONG_BREAK -> "长休息"
    }
    val timeText = "%02d:%02d".format(state.remainingSecs / 60, state.remainingSecs % 60)

    Column(
        modifier = modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // 今日已完成番茄数（来自数据库真实完成记录，跳过/重置不计入）
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = accent.copy(alpha = 0.12f),
        ) {
            Text(
                text = "今日已完成 ${state.completedToday} 个番茄",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = accent,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }

        Spacer(Modifier.height(28.dp))

        TimerRing(
            progress = if (countdown) 1f - state.progress else state.progress,
            timeText = timeText,
            label = label,
            accent = accent,
        )

        if (state.roundType == RoundType.WORK && (state.isRunning || state.isPaused) && state.focusTask.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text("${state.focusIssue} · ${state.focusTask}", color = c.foreground, fontSize = 14.sp,
                maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }

        Spacer(Modifier.height(36.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoundIconButton(
                icon = Icons.Default.Refresh,
                contentDescription = "重置",
                tint = c.foreground.copy(alpha = 0.7f),
                onClick = onReset,
            )

            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(accent),
                contentAlignment = Alignment.Center,
            ) {
                IconButton(onClick = onToggle, modifier = Modifier.size(72.dp)) {
                    Icon(
                        imageVector = if (state.isRunning) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (state.isRunning) "暂停" else "开始",
                        tint = Color.White,
                        modifier = Modifier.size(34.dp),
                    )
                }
            }

            RoundIconButton(
                icon = Icons.Default.SkipNext,
                contentDescription = "跳过",
                tint = c.foreground.copy(alpha = 0.7f),
                onClick = onSkip,
            )
        }

        Spacer(Modifier.height(20.dp))

        Text(
            text = when {
                state.isRunning -> "计时中"
                state.isPaused -> "已暂停"
                else -> "点击开始"
            },
            fontSize = 12.sp,
            color = c.foreground.copy(alpha = 0.45f),
        )
    }
}

@Composable
private fun RoundIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.08f)),
        contentAlignment = Alignment.Center,
    ) {
        IconButton(onClick = onClick) {
            Icon(icon, contentDescription, tint = tint, modifier = Modifier.size(22.dp))
        }
    }
}
