package com.splode.pomotroid.ui.screens

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.splode.pomotroid.ui.theme.themeColors
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * 番茄结束强提醒界面。
 *
 * 设计目标：强心理暗示 —— 明确告诉用户「该工作了」，
 * 并且必须手动点「开始下一个番茄」才会消失（除非配置了自动收起）。
 */
@Composable
fun ReminderScreen(
    strong: Boolean,
    popupCount: Int,
    intervalMins: Int,
    autoDismissSecs: Int,
    onStartNextWork: () -> Unit,
    onDismiss: () -> Unit,
    onSnooze: (Int) -> Unit = {},
    /** true：启动时的「督促开始工作」提醒（没有番茄刚结束）。 */
    idle: Boolean = false,
    resumeCurrent: Boolean = false,
    paused: Boolean = false,
) {
    val c = themeColors
    val accent = c.focusRound

    // 呼吸动画：让界面「活」起来，吸引注意力
    val transition = rememberInfiniteTransition(label = "pulse")
    val pulse by transition.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseScale",
    )

    // 自动收起倒计时（仅轻提醒且开启时）
    var remaining by remember { mutableIntStateOf(autoDismissSecs) }
    LaunchedEffect(autoDismissSecs) {
        if (autoDismissSecs <= 0) return@LaunchedEffect
        while (remaining > 0) {
            delay(1000)
            remaining--
        }
        onDismiss()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        accent.copy(alpha = 0.22f),
                        c.background,
                        c.background,
                    )
                )
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 32.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            // 呼吸的番茄圆
            Box(
                modifier = Modifier
                    .size(140.dp)
                    .scale(pulse)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(96.dp)
                        .clip(CircleShape)
                        .background(accent),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("🍅", fontSize = 44.sp)
                }
            }

            Spacer(Modifier.height(40.dp))

            Text(
                text = if (paused) "计时已暂停" else "该工作了",
                fontSize = 40.sp,
                fontWeight = FontWeight.Bold,
                color = c.foreground,
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(14.dp))

            Text(
                text = if (paused) {
                    "暂停时间到了，请继续计时或开始新的番茄。"
                } else if (popupCount <= 1) {
                    if (idle) "还没开始今天的第一个番茄，现在就点" else "番茄已结束，开始下一个吧"
                } else {
                    "已经提醒你 $popupCount 次了"
                },
                fontSize = 16.sp,
                color = c.foreground.copy(alpha = 0.65f),
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(8.dp))

            Text(
                text = "下一个番茄需要你手动开始 · 每 $intervalMins 分钟提醒一次",
                fontSize = 12.sp,
                color = c.foreground.copy(alpha = 0.4f),
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(48.dp))

            Button(
                onClick = onStartNextWork,
                colors = ButtonDefaults.buttonColors(containerColor = accent),
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier.fillMaxWidth().height(58.dp),
            ) {
                Icon(Icons.Default.PlayArrow, null, tint = Color.White)
                Spacer(Modifier.size(8.dp))
                Text(
                    if (resumeCurrent) "继续当前计时" else "开始下一个番茄",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
            }

            Spacer(Modifier.height(12.dp))

            TextButton(onClick = onDismiss) {
                Text(
                    text = if (autoDismissSecs > 0) "稍后（$remaining 秒后自动收起）" else "稍后再说",
                    fontSize = 14.sp,
                    color = c.foreground.copy(alpha = 0.5f),
                )
            }

            Spacer(Modifier.height(20.dp))

            // 临时静默：直接在提醒界面里配置，不必再进设置
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(c.foreground.copy(alpha = 0.08f))
            )

            Spacer(Modifier.height(16.dp))

            Text(
                text = "临时静默提醒",
                fontSize = 11.sp,
                letterSpacing = 1.sp,
                color = c.foreground.copy(alpha = 0.45f),
            )

            Spacer(Modifier.height(10.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1, 3, 5, 12, 24).forEach { h ->
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                            .clip(RoundedCornerShape(19.dp))
                            .background(c.foreground.copy(alpha = 0.08f))
                            .clickable { onSnooze(h) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "${h}h",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = c.foreground.copy(alpha = 0.8f),
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // 自定义 1–24 小时
            var custom by remember { mutableIntStateOf(6) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                androidx.compose.material3.Slider(
                    value = custom.toFloat(),
                    onValueChange = { custom = it.roundToInt() },
                    valueRange = 1f..24f,
                    steps = 22,
                    modifier = Modifier.weight(1f),
                    colors = androidx.compose.material3.SliderDefaults.colors(
                        thumbColor = c.focusRound,
                        activeTrackColor = c.focusRound,
                    ),
                )
                Text(
                    "${custom}h",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.focusRound,
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(c.focusRound)
                        .clickable { onSnooze(custom) }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                ) {
                    Text(
                        "确定",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = c.background,
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            Text(
                text = "可自由选择 1–24 小时，到期自动恢复提醒",
                fontSize = 10.sp,
                color = c.foreground.copy(alpha = 0.35f),
            )
        }
    }
}
