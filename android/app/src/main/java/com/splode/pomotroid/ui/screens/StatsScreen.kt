package com.splode.pomotroid.ui.screens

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.splode.pomotroid.data.Db
import com.splode.pomotroid.ui.components.Heatmap
import com.splode.pomotroid.ui.theme.themeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar

@Composable
fun StatsScreen(
    heatmap: List<Db.HeatmapEntry>,
    allTime: Db.AllTime,
    streak: Db.Streak,
    today: Db.TodayStat,
    db: Db,
    modifier: Modifier = Modifier,
) {
    val c = themeColors
    val currentYear = remember { Calendar.getInstance().get(Calendar.YEAR) }
    var year by remember { mutableIntStateOf(currentYear) }

    // 周期视图状态
    var period by remember { mutableIntStateOf(1) } // 0=日 1=周 2=月 3=年
    var anchor by remember { mutableStateOf(Calendar.getInstance()) }
    var rangeStat by remember { mutableStateOf<Db.RangeStat?>(null) }
    var loading by remember { mutableStateOf(false) }

    val firstYear = remember(heatmap) {
        heatmap.firstOrNull()?.date?.take(4)?.toIntOrNull() ?: currentYear
    }
    // 始终保留至少 1 年回看窗口。否则只有今年数据时两个箭头都会被禁用，
    // 用户会以为「点击没反应」；但也别放出 5 年空白年份。
    val minYear = remember(firstYear, currentYear) { minOf(firstYear, currentYear - 1) }

    LaunchedEffect(period, anchor.time) {
        loading = true
        withContext(Dispatchers.IO) {
            val (start, end) = periodRange(period, anchor)
            rangeStat = db.rangeStats(start, end)
        }
        loading = false
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
    ) {
        Text("统计", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = c.foreground)
        Spacer(Modifier.height(16.dp))

        // 周期切换 + 左右翻页
        PeriodNav(
            period = period,
            anchor = anchor,
            onPeriod = { period = it },
            onShift = { delta -> anchor = shiftAnchor(period, anchor, delta) },
            onToday = { anchor = Calendar.getInstance() },
        )

        Spacer(Modifier.height(14.dp))

        // 周期概览
        val rs = rangeStat
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatCard("番茄", "${rs?.rounds ?: 0}", "个", Modifier.weight(1f))
            StatCard("专注", formatHours(rs?.focusSecs ?: 0), "", Modifier.weight(1f))
            StatCard(
                "完成率",
                if ((rs?.started ?: 0) > 0) "${(rs!!.rounds * 100 / rs.started)}%" else "—",
                "",
                Modifier.weight(1f),
            )
        }

        Spacer(Modifier.height(14.dp))

        // 周期柱状图
        Card(
            colors = CardDefaults.cardColors(containerColor = c.foreground.copy(alpha = 0.04f)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    if (period == 0) "时段分布" else "每日分布",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = c.foreground,
                )
                Spacer(Modifier.height(12.dp))
                if (loading) {
                    Text("加载中…", fontSize = 11.sp, color = c.foreground.copy(alpha = 0.4f))
                } else if ((rs?.rounds ?: 0) == 0) {
                    Text("该周期没有完成的番茄", fontSize = 11.sp, color = c.foreground.copy(alpha = 0.4f))
                } else {
                    PeriodBars(period, anchor, rs!!, c.focusRound, c.foreground.copy(alpha = 0.1f))
                }
            }
        }

        Spacer(Modifier.height(24.dp))

        // 热力图
        Card(
            colors = CardDefaults.cardColors(containerColor = c.foreground.copy(alpha = 0.04f)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "$year 年",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = c.foreground,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // 用 surface + clickable 而不是 IconButton：IconButton 自带
                        // 48dp 最小触摸区与 ripple 内边距，在窄卡片里容易点不中。
                        YearNavButton(
                            enabled = year > minYear,
                            onClick = { year -= 1 },
                            icon = Icons.Default.ChevronLeft,
                            label = "上一年",
                        )
                        YearNavButton(
                            enabled = year < currentYear,
                            onClick = { year += 1 },
                            icon = Icons.Default.ChevronRight,
                            label = "下一年",
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                Heatmap(entries = heatmap, year = year)
            }
        }

        Spacer(Modifier.height(24.dp))

        // 累计
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatCard("累计", "${allTime.completedRounds}", "个番茄", Modifier.weight(1f))
            StatCard("连续", "${streak.current}", "天", Modifier.weight(1f))
            StatCard("最长", "${streak.longest}", "天", Modifier.weight(1f))
        }

        Spacer(Modifier.height(24.dp))
    }
}

/** 计算周期区间（含两端，YYYY-MM-DD）。 */
private fun periodRange(period: Int, anchor: Calendar): Pair<String, String> {
    val d = anchor.clone() as Calendar
    return when (period) {
        0 -> {
            val s = fmtDate(d)
            s to s
        }
        1 -> {
            val dow = (d.get(Calendar.DAY_OF_WEEK) + 5) % 7 // 周一为 0
            d.add(Calendar.DAY_OF_MONTH, -dow)
            val s = fmtDate(d)
            d.add(Calendar.DAY_OF_MONTH, 6)
            s to fmtDate(d)
        }
        2 -> {
            val s = fmtDate(Calendar.getInstance().apply {
                set(d.get(Calendar.YEAR), d.get(Calendar.MONTH), 1)
            })
            val e = fmtDate(Calendar.getInstance().apply {
                set(d.get(Calendar.YEAR), d.get(Calendar.MONTH), d.getActualMaximum(Calendar.DAY_OF_MONTH))
            })
            s to e
        }
        else -> {
            val s = fmtDate(Calendar.getInstance().apply { set(d.get(Calendar.YEAR), 0, 1) })
            val e = fmtDate(Calendar.getInstance().apply { set(d.get(Calendar.YEAR), 11, 31) })
            s to e
        }
    }
}

private fun shiftAnchor(period: Int, anchor: Calendar, delta: Int): Calendar {
    val d = anchor.clone() as Calendar
    when (period) {
        0 -> d.add(Calendar.DAY_OF_MONTH, delta)
        1 -> d.add(Calendar.DAY_OF_MONTH, delta * 7)
        2 -> d.add(Calendar.MONTH, delta)
        else -> d.add(Calendar.YEAR, delta)
    }
    return d
}

private fun fmtDate(d: Calendar): String =
    "%04d-%02d-%02d".format(
        d.get(Calendar.YEAR),
        d.get(Calendar.MONTH) + 1,
        d.get(Calendar.DAY_OF_MONTH),
    )

@Composable
private fun PeriodNav(
    period: Int,
    anchor: Calendar,
    onPeriod: (Int) -> Unit,
    onShift: (Int) -> Unit,
    onToday: () -> Unit,
) {
    val c = themeColors
    val labels = listOf("日", "周", "月", "年")
    val today = Calendar.getInstance()
    val atLatest = remember(period, anchor.time) {
        val (_, end) = periodRange(period, anchor)
        end >= fmtDate(today)
    }

    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            labels.forEachIndexed { i, label ->
                val active = period == i
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(32.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (active) c.focusRound
                            else c.foreground.copy(alpha = 0.06f)
                        )
                        .clickable { onPeriod(i) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) c.background else c.foreground.copy(alpha = 0.7f),
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            IconButton(onClick = { onShift(-1) }) {
                Icon(Icons.Default.ChevronLeft, "上一周期", tint = c.foreground)
            }
            Text(
                text = periodTitle(period, anchor),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = c.foreground,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onToday)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
            IconButton(onClick = { onShift(1) }, enabled = !atLatest) {
                Icon(
                    Icons.Default.ChevronRight,
                    "下一周期",
                    tint = if (atLatest) c.foreground.copy(alpha = 0.25f) else c.foreground,
                )
            }
        }
    }
}

private fun periodTitle(period: Int, anchor: Calendar): String {
    val y = anchor.get(Calendar.YEAR)
    val m = anchor.get(Calendar.MONTH) + 1
    val d = anchor.get(Calendar.DAY_OF_MONTH)
    return when (period) {
        0 -> "$y 年 $m 月 $d 日"
        1 -> {
            val (s, e) = periodRange(1, anchor)
            "${s.substring(5)} – ${e.substring(5)}"
        }
        2 -> "$y 年 $m 月"
        else -> "$y 年"
    }
}

@Composable
private fun PeriodBars(
    period: Int,
    anchor: Calendar,
    stat: Db.RangeStat,
    accent: androidx.compose.ui.graphics.Color,
    track: androidx.compose.ui.graphics.Color,
) {
    val c = themeColors
    val values: List<Int>
    val labels: List<String>
    when (period) {
        0 -> {
            values = stat.hourly.toList()
            labels = values.indices.map { if (it % 6 == 0) "$it" else "" }
        }
        3 -> {
            // 年视图按**月**聚合 12 根柱子。若按 365 天铺开会把每根压到
            // 不足 1px，视觉上就是一片空白（用户反馈的「年分布啥都没有」）。
            val byMonth = IntArray(12)
            for (d in stat.days) {
                val m = d.date.substring(5, 7).toIntOrNull() ?: continue
                if (m in 1..12) byMonth[m - 1] += d.rounds
            }
            values = byMonth.toList()
            // 12 个月标签在手机窄屏放不下，只标注奇数月，避免文字互相挤压
            labels = (1..12).map { if (it % 2 == 1) "$it" else "" }
        }
        else -> {
            val byDate = stat.days.associate { it.date to it.rounds }
            val (start, end) = periodRange(period, anchor)
            val out = ArrayList<Int>()
            val lab = ArrayList<String>()
            val cur = Calendar.getInstance().apply {
                val p = start.split("-")
                set(p[0].toInt(), p[1].toInt() - 1, p[2].toInt())
            }
            val endCal = Calendar.getInstance().apply {
                val p = end.split("-")
                set(p[0].toInt(), p[1].toInt() - 1, p[2].toInt())
            }
            while (!cur.after(endCal)) {
                val ds = fmtDate(cur)
                out.add(byDate[ds] ?: 0)
                lab.add(
                    when (period) {
                        1 -> listOf("一", "二", "三", "四", "五", "六", "日")[
                            (cur.get(Calendar.DAY_OF_WEEK) + 5) % 7
                        ]
                        else -> if (cur.get(Calendar.DAY_OF_MONTH) % 5 == 1)
                            "${cur.get(Calendar.DAY_OF_MONTH)}" else ""
                    }
                )
                cur.add(Calendar.DAY_OF_MONTH, 1)
            }
            values = out
            labels = lab
        }
    }

    val max = (values.maxOrNull() ?: 0)
        .coerceAtLeast(1)
        .coerceAtLeast(stat.peakDayRounds)

    Column {
        // 柱子区域：固定高度，标签不参与其中，零值柱基线必然齐平
        Row(
            modifier = Modifier.fillMaxWidth().height(90.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            values.forEach { v ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height((4 + (v.toFloat() / max) * 62).dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(if (v > 0) accent else track)
                )
            }
        }
        // 标签放在柱子区域**之外**的独立一行。
        // 若把标签塞进每根柱子的列里，标签高度会挤占柱高，
        // 零值柱的灰色基线就会被顶起来、高低不齐。
        Spacer(Modifier.height(3.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            labels.forEach { label ->
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text(
                        label,
                        fontSize = 7.sp,
                        color = track.copy(alpha = 0.9f),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
        // 明确柱高基准，避免「为什么 1 个和 17 个一样高」的困惑
        Spacer(Modifier.height(6.dp))
        Text(
            "柱高统一按历史单日最高 $max 个番茄换算，灰色为未完成日",
            fontSize = 9.sp,
            color = c.foreground.copy(alpha = 0.45f),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun YearNavButton(
    enabled: Boolean,
    onClick: () -> Unit,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
) {
    val c = themeColors
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            label,
            tint = if (enabled) c.foreground else c.foreground.copy(alpha = 0.25f),
        )
    }
}

@Composable
private fun StatCard(label: String, value: String, unit: String, modifier: Modifier = Modifier) {
    val c = themeColors
    Card(
        colors = CardDefaults.cardColors(containerColor = c.foreground.copy(alpha = 0.04f)),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier,
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(label, fontSize = 11.sp, color = c.foreground.copy(alpha = 0.5f))
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(value, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = c.foreground)
                if (unit.isNotEmpty()) {
                    Spacer(Modifier.width(3.dp))
                    Text(unit, fontSize = 11.sp, color = c.foreground.copy(alpha = 0.5f))
                }
            }
        }
    }
}

@Composable
private fun HourlyBars(hourly: IntArray, accent: androidx.compose.ui.graphics.Color, track: androidx.compose.ui.graphics.Color) {
    val max = (hourly.maxOrNull() ?: 0).coerceAtLeast(1)
    Row(
        modifier = Modifier.fillMaxWidth().height(80.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        hourly.forEachIndexed { hour, count ->
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height((4 + (count.toFloat() / max) * 60).dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(if (count > 0) accent else track)
                )
                if (hour % 6 == 0) {
                    Spacer(Modifier.height(3.dp))
                    Text("$hour", fontSize = 7.sp, color = track.copy(alpha = 0.9f))
                }
            }
        }
    }
}

private fun formatHours(secs: Long): String {
    val h = secs / 3600.0
    return if (h >= 10) "${h.toInt()}h" else "%.1fh".format(h)
}
