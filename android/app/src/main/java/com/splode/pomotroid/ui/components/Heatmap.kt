package com.splode.pomotroid.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.splode.pomotroid.data.Db
import com.splode.pomotroid.ui.theme.themeColors
import java.util.Calendar

/**
 * GitHub 贡献图风格的年视图热力图。
 *
 * 手机上横向 53 列放不下，改为**竖排**布局：每周一行（7 格），
 * 从上到下按时间顺序排列，月份标签在左侧。这样既不需要横向滚动，
 * 也不会出现标签被裁切的问题，视觉上更接近「时间轴」。
 */
@Composable
fun Heatmap(
    entries: List<Db.HeatmapEntry>,
    year: Int,
    modifier: Modifier = Modifier,
) {
    val c = themeColors
    val byDate = remember(entries) { entries.associate { it.date to it.count } }

    val grid = remember(year, byDate) { buildGrid(year, byDate) }
    val gap = 3.dp
    val scrollState = rememberScrollState()

    // 自动定位到当前周
    val todayWeek = remember(year, grid) {
        val cal = Calendar.getInstance()
        val todayStr = "%04d-%02d-%02d".format(
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
        )
        grid.weeks.indexOfFirst { week -> week.any { it.date == todayStr } }
    }

    var tooltip by remember { mutableStateOf<Pair<String, Int>?>(null) }

    Column(modifier = modifier) {
        // 竖排：每周一行，左侧月份标签 + 7 个格子。
        // 格子尺寸按可用宽度自适应，避免右侧留白。
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val labelWidth = 30.dp
            val cell = ((maxWidth - labelWidth - gap * 7) / 7).coerceIn(10.dp, 40.dp)
            val rowHeightPx = with(LocalDensity.current) { (cell + gap).toPx() }

            LaunchedEffect(year, todayWeek, rowHeightPx) {
                if (todayWeek >= 0) {
                    // 让当前周大致落在可视区中部
                    val target = (todayWeek * rowHeightPx - rowHeightPx * 6).toInt().coerceAtLeast(0)
                    scrollState.scrollTo(target)
                } else {
                    scrollState.scrollTo(0)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                grid.weeks.forEachIndexed { weekIndex, week ->
                    val monthLabel = grid.months.firstOrNull { it.first == weekIndex }?.second
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        // 月份标签固定宽度，避免格子错位
                        Box(modifier = Modifier.width(labelWidth), contentAlignment = Alignment.CenterEnd) {
                            if (monthLabel != null) {
                                Text(
                                    text = monthLabel,
                                    fontSize = 9.sp,
                                    color = c.foreground.copy(alpha = 0.55f),
                                    maxLines = 1,
                                )
                            }
                        }
                        week.forEach { day ->
                            Box(
                                modifier = Modifier
                                    .size(cell)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(levelColor(day.level, c.heat0, c.heat1, c.heat2, c.heat3))
                                    .pointerInput(day.date) {
                                        detectTapGestures(
                                            onTap = {
                                                tooltip = if (day.dimmed) null else day.date to day.count
                                            }
                                        )
                                    }
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // 图例 + 选中提示
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tooltip?.let { (date, count) ->
                Text(
                    text = "$date · $count 个番茄",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.foreground,
                )
            } ?: Spacer(Modifier.width(1.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("少", fontSize = 9.sp, color = c.foreground.copy(alpha = 0.5f))
                Spacer(Modifier.width(4.dp))
                listOf(c.heat0, c.heat1, c.heat2, c.heat3).forEach {
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 1.dp)
                            .size(9.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(it)
                    )
                }
                Spacer(Modifier.width(4.dp))
                Text("多", fontSize = 9.sp, color = c.foreground.copy(alpha = 0.5f))
            }
        }
    }
}

private fun levelColor(level: Int, h0: Color, h1: Color, h2: Color, h3: Color): Color = when (level) {
    1 -> h1
    2 -> h2
    3 -> h3
    else -> h0
}

private fun dowLabel(row: Int): String = when (row) {
    1 -> "一"
    3 -> "三"
    5 -> "五"
    else -> ""
}

data class HeatCell(val date: String, val count: Int, val level: Int, val dimmed: Boolean)

data class HeatGrid(
    val weeks: List<List<HeatCell>>,
    val months: List<Pair<Int, String>>,
)

private val MONTH_NAMES = listOf(
    "1月", "2月", "3月", "4月", "5月", "6月",
    "7月", "8月", "9月", "10月", "11月", "12月"
)

/** 与桌面版 `buildGridForYear` 相同的网格构建逻辑。 */
fun buildGrid(year: Int, byDate: Map<String, Int>): HeatGrid {
    val cal = Calendar.getInstance()
    cal.clear()
    cal.set(year, Calendar.JANUARY, 1)
    // 回退到当周的周日
    while (cal.get(Calendar.DAY_OF_WEEK) != Calendar.SUNDAY) {
        cal.add(Calendar.DAY_OF_MONTH, -1)
    }
    val gridStart = cal.timeInMillis

    val endCal = Calendar.getInstance()
    endCal.clear()
    endCal.set(year, Calendar.DECEMBER, 31)
    while (endCal.get(Calendar.DAY_OF_WEEK) != Calendar.SATURDAY) {
        endCal.add(Calendar.DAY_OF_MONTH, 1)
    }
    val gridEnd = endCal.timeInMillis

    val msPerWeek = 7L * 24 * 60 * 60 * 1000
    val weekCount = (((gridEnd - gridStart) / msPerWeek).toInt() + 1).coerceAtLeast(1)

    val today = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    val weeks = ArrayList<List<HeatCell>>(weekCount)
    val months = ArrayList<Pair<Int, String>>()
    var lastMonth = -1

    val cursor = Calendar.getInstance()
    cursor.timeInMillis = gridStart

    for (w in 0 until weekCount) {
        val col = ArrayList<HeatCell>(7)
        for (d in 0 until 7) {
            val dateStr = fmtDate(cursor)
            val count = byDate[dateStr] ?: 0
            val dimmed = cursor.timeInMillis > today || cursor.get(Calendar.YEAR) != year
            val level = if (dimmed || count == 0) 0 else if (count <= 3) 1 else if (count <= 7) 2 else 3
            col.add(HeatCell(dateStr, count, level, dimmed))
            cursor.add(Calendar.DAY_OF_MONTH, 1)
        }

        val firstOfWeek = Calendar.getInstance().apply {
            timeInMillis = gridStart + w * msPerWeek
        }
        val month = firstOfWeek.get(Calendar.MONTH)
        if (firstOfWeek.get(Calendar.YEAR) == year && month != lastMonth) {
            months.add(w to MONTH_NAMES[month])
            lastMonth = month
        }
        weeks.add(col)
    }

    return HeatGrid(weeks, months)
}

private fun fmtDate(cal: Calendar): String = "%04d-%02d-%02d".format(
    cal.get(Calendar.YEAR),
    cal.get(Calendar.MONTH) + 1,
    cal.get(Calendar.DAY_OF_MONTH)
)
