package com.splode.pomotroid.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.splode.pomotroid.data.Db
import com.splode.pomotroid.ui.theme.themeColors
import java.util.Calendar

/**
 * GitHub 贡献图风格的年视图热力图（横向）。
 *
 * 布局要点（之前「横轴纵轴和图上不一致」的根因）：
 * 旧实现把「月份标签 + 7 天」塞进同一个每周 Column 里，而月份文字（如「10月」）
 * 远宽于 12dp 的格子，会把那一列撑宽，导致后续列相对左侧星期标签逐列错位。
 *
 * 现在改为**按星期分行**：顶部月份标签单独一行、宽度按该月实际跨越的周数计算，
 * 下面 7 行每行的格子宽度完全一致，因此纵轴与横轴必然对齐。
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
    val weekCount = grid.weekCount

    val gap = 3.dp
    val cell = 13.dp
    val stride = cell + gap
    val dowLabelWidth = 16.dp
    val monthLabelHeight = 14.dp

    val scrollState = rememberScrollState()

    // 当前周所在的列索引，用于自动滚动定位
    val todayWeek = remember(year, grid) {
        val cal = Calendar.getInstance()
        val todayStr = "%04d-%02d-%02d".format(
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
        )
        grid.columns.indexOfFirst { col -> col.any { it.date == todayStr } }
    }
    val stridePx = with(LocalDensity.current) { stride.toPx() }
    LaunchedEffect(year, todayWeek, stridePx) {
        if (todayWeek >= 0) {
            // 让当前周落在可视区偏右位置，左侧留出上下文
            val target = (todayWeek * stridePx - stridePx * 6).toInt().coerceAtLeast(0)
            scrollState.scrollTo(target)
        } else {
            scrollState.scrollTo(0)
        }
    }

    Column(modifier = modifier) {
        Row {
            // 左侧固定星期标签列
            Column(modifier = Modifier.width(dowLabelWidth)) {
                Spacer(Modifier.height(monthLabelHeight))
                for (dow in 0 until 7) {
                    Box(
                        modifier = Modifier.height(cell),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        val label = dowLabel(dow)
                        if (label.isNotEmpty()) {
                            Text(
                                text = label,
                                fontSize = 8.sp,
                                color = c.foreground.copy(alpha = 0.5f),
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                    if (dow < 6) Spacer(Modifier.height(gap))
                }
            }

            Spacer(Modifier.width(2.dp))

            // 右侧：整块横向滚动
            Column(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(scrollState),
            ) {
                // 月份标签行：绝对定位，标签宽度不参与布局，
                // 因此不会像固定宽度 Box 那样把列撑宽导致错位。
                Box(
                    modifier = Modifier
                        .width(stride * weekCount - gap)
                        .height(monthLabelHeight),
                ) {
                    grid.monthSpans.forEach { span ->
                        Text(
                            text = span.label,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.foreground.copy(alpha = 0.6f),
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.offset(x = stride * span.startWeek),
                        )
                    }
                }

                // 7 行，每行 = 所有周在该星期上的切片
                for (dow in 0 until 7) {
                    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                        for (w in 0 until weekCount) {
                            val day = grid.columns.getOrNull(w)?.getOrNull(dow)
                            if (day == null) {
                                Box(modifier = Modifier.size(cell))
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(cell)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(
                                            levelColor(day.level, c.heat0, c.heat1, c.heat2, c.heat3)
                                        )
                                )
                            }
                        }
                    }
                    if (dow < 6) Spacer(Modifier.height(gap))
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // 图例
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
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

private fun levelColor(level: Int, h0: Color, h1: Color, h2: Color, h3: Color): Color = when (level) {
    1 -> h1
    2 -> h2
    3 -> h3
    else -> h0
}

/** 行号 0=周一 … 6=周日（周一为一周起点）。 */
private fun dowLabel(row: Int): String = when (row) {
    0 -> "一"
    2 -> "三"
    4 -> "五"
    else -> ""
}

data class HeatCell(val date: String, val count: Int, val level: Int, val dimmed: Boolean)

/** 月份标签：定位在第 startWeek 周那一列。 */
data class MonthSpan(val startWeek: Int, val label: String)

data class HeatGrid(
    /** columns[week][dayOfWeek]，dayOfWeek 0=周一 … 6=周日 */
    val columns: List<List<HeatCell>>,
    val monthSpans: List<MonthSpan>,
    val weekCount: Int,
)

private val MONTH_NAMES = listOf(
    "1月", "2月", "3月", "4月", "5月", "6月",
    "7月", "8月", "9月", "10月", "11月", "12月"
)

/** 与桌面版 `buildGridForYear` 相同的网格构建逻辑（周一为一周起点）。 */
fun buildGrid(year: Int, byDate: Map<String, Int>): HeatGrid {
    val cal = Calendar.getInstance()
    cal.clear()
    cal.set(year, Calendar.JANUARY, 1)
    // 回退到当周的周一
    while (cal.get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY) {
        cal.add(Calendar.DAY_OF_MONTH, -1)
    }
    val gridStart = cal.timeInMillis

    val endCal = Calendar.getInstance()
    endCal.clear()
    endCal.set(year, Calendar.DECEMBER, 31)
    while (endCal.get(Calendar.DAY_OF_WEEK) != Calendar.SUNDAY) {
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

    val columns = ArrayList<List<HeatCell>>(weekCount)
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
        columns.add(col)
    }

    // 月份标签：按「该月 1 号所在的那一列」定位。
    //
    // 旧实现用「该周周一所属月份」判断，周一落在上月时整月标签会右移一整列，
    // 1 号是周日时更会错位一周 —— 这就是「横坐标月份对不上图」的根因。
    //
    // 列号必须用整除（floor）而不是四舍五入：1 号通常落在某周的中间，
    // 四舍五入会把它推到下一列（如 2024-03-01 属于第 8 列，round 却给 9）。
    val monthSpans = ArrayList<MonthSpan>(12)
    for (mo in 0 until 12) {
        val first = Calendar.getInstance().apply {
            clear()
            set(year, mo, 1)
        }
        val days = ((first.timeInMillis - gridStart) / (24L * 60 * 60 * 1000)).toInt()
        val weekIdx = days / 7
        if (weekIdx < 0 || weekIdx >= weekCount) continue
        monthSpans.add(MonthSpan(weekIdx, MONTH_NAMES[mo]))
    }

    return HeatGrid(columns, monthSpans, weekCount)
}

private fun fmtDate(cal: Calendar): String = "%04d-%02d-%02d".format(
    cal.get(Calendar.YEAR),
    cal.get(Calendar.MONTH) + 1,
    cal.get(Calendar.DAY_OF_MONTH)
)
