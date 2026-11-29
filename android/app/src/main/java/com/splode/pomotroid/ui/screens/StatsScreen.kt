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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import java.util.Calendar

@Composable
fun StatsScreen(
    heatmap: List<Db.HeatmapEntry>,
    allTime: Db.AllTime,
    streak: Db.Streak,
    today: Db.TodayStat,
    modifier: Modifier = Modifier,
) {
    val c = themeColors
    val currentYear = remember { Calendar.getInstance().get(Calendar.YEAR) }
    var year by remember { mutableIntStateOf(currentYear) }

    val firstYear = remember(heatmap) {
        heatmap.firstOrNull()?.date?.take(4)?.toIntOrNull() ?: currentYear
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
    ) {
        Text("统计", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = c.foreground)
        Spacer(Modifier.height(16.dp))

        // 概览卡片
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatCard("今日", "${today.rounds}", "个番茄", Modifier.weight(1f))
            StatCard("连续", "${streak.current}", "天", Modifier.weight(1f))
            StatCard("最长", "${streak.longest}", "天", Modifier.weight(1f))
        }

        Spacer(Modifier.height(10.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatCard("累计", "${allTime.completedRounds}", "个番茄", Modifier.weight(1f))
            StatCard("专注时长", formatHours(allTime.totalSecs), "", Modifier.weight(1f))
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
                        IconButton(
                            onClick = { if (year > firstYear) year-- },
                            enabled = year > firstYear,
                        ) {
                            Icon(
                                Icons.Default.ChevronLeft,
                                "上一年",
                                tint = if (year > firstYear) c.foreground else c.foreground.copy(alpha = 0.25f),
                            )
                        }
                        IconButton(
                            onClick = { if (year < currentYear) year++ },
                            enabled = year < currentYear,
                        ) {
                            Icon(
                                Icons.Default.ChevronRight,
                                "下一年",
                                tint = if (year < currentYear) c.foreground else c.foreground.copy(alpha = 0.25f),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                Heatmap(entries = heatmap, year = year)
            }
        }

        Spacer(Modifier.height(24.dp))

        // 今日时段分布
        Card(
            colors = CardDefaults.cardColors(containerColor = c.foreground.copy(alpha = 0.04f)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    "今日时段分布",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = c.foreground,
                )
                Spacer(Modifier.height(12.dp))
                HourlyBars(today.hourly, c.focusRound, c.foreground.copy(alpha = 0.1f))
            }
        }

        Spacer(Modifier.height(24.dp))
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
