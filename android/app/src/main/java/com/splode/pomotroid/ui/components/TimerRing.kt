package com.splode.pomotroid.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.splode.pomotroid.ui.theme.themeColors

/**
 * 环形进度 + 剩余时间。与桌面版 TimerDial 视觉一致：
 * 底环 + 进度弧 + 发光效果。
 *
 * 字号按 [size] 自适应，因此同一个组件既能用于主界面大环，
 * 也能用于悬浮球小环而不会被裁切。
 */
@Composable
fun TimerRing(
    progress: Float,
    timeText: String,
    label: String,
    accent: Color,
    size: Dp = 260.dp,
    strokeWidth: Dp = 14.dp,
    modifier: Modifier = Modifier,
) {
    val c = themeColors
    val animated by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(600),
        label = "progress",
    )

    // 时间字号约为直径的 20%，标签约为 5%，保证任何尺寸下都不溢出
    val timeFontSize = (size.value * 0.20f).coerceIn(9f, 52f).sp
    val labelFontSize = (size.value * 0.05f).coerceIn(6f, 13f).sp

    Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = strokeWidth.toPx()
            val inset = stroke / 2
            val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
            val topLeft = Offset(inset, inset)

            // 底环
            drawArc(
                color = c.foreground.copy(alpha = 0.12f),
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )

            // 进度弧（从 12 点方向顺时针）
            if (animated > 0f) {
                drawArc(
                    brush = Brush.sweepGradient(
                        listOf(accent.copy(alpha = 0.75f), accent, accent.copy(alpha = 0.75f))
                    ),
                    startAngle = -90f,
                    sweepAngle = 360f * animated,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = timeText,
                fontSize = timeFontSize,
                fontWeight = FontWeight.Light,
                fontFamily = FontFamily.Monospace,
                color = c.foreground,
                maxLines = 1,
            )
            if (label.isNotEmpty()) {
                Text(
                    text = label,
                    fontSize = labelFontSize,
                    letterSpacing = 2.sp,
                    color = accent,
                    maxLines = 1,
                )
            }
        }
    }
}
