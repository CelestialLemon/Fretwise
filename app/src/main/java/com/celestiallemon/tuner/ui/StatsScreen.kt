package com.celestiallemon.tuner.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.celestiallemon.tuner.practice.Period
import com.celestiallemon.tuner.practice.PracticeHistory
import com.celestiallemon.tuner.practice.PracticeStats
import com.celestiallemon.tuner.practice.streak
import com.celestiallemon.tuner.repertoire.RepertoireUiState
import java.time.format.DateTimeFormatter

private fun duration(ms: Long): String = when {
    ms >= 3_600_000 -> "${ms / 3_600_000}h ${ms / 60_000 % 60}m"
    ms >= 60_000 -> "${ms / 60_000}m ${ms / 1000 % 60}s"
    ms in 1..999 -> "<1s"
    else -> "${ms / 1000}s"
}

@Composable
fun StatsScreen(history: PracticeHistory, state: RepertoireUiState) {
    var period by rememberSaveable { mutableStateOf(Period.Week) }
    val stats = remember(history, state.today, period) { PracticeStats(history, state.today, period) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 28.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Practice stats", Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge)
            val streak = history.streak(state.today)
            if (streak > 0) {
                Icon(Icons.Rounded.LocalFireDepartment, null, tint = Palette.Brass)
                Text("$streak day streak", style = MaterialTheme.typography.labelLarge)
            }
        }
        Column(Modifier.padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            SegmentedPicker(Period.entries, period, { it.label }, { period = it }, Modifier.fillMaxWidth())
            StatPanel {
                Overline("Time practiced")
                Text(duration(stats.total), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                TimeChart(stats)
                HorizontalDivider(Modifier.padding(vertical = 14.dp), color = Palette.SurfaceHighest)
                Row(Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("${stats.days} of ${period.bars * period.daysPerBar}", style = MaterialTheme.typography.titleLarge)
                        Text("Days played", style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(duration(stats.average), style = MaterialTheme.typography.titleLarge)
                        Text("Avg. per active day", style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
                    }
                }
            }
            if (stats.total == 0L) {
                Text("No practice logged for this period", style = MaterialTheme.typography.titleLarge)
            } else {
                StatPanel {
                    Text("Practice mix", style = MaterialTheme.typography.titleLarge)
                    Row(Modifier.padding(vertical = 16.dp).fillMaxWidth().height(14.dp).clip(CircleShape)) {
                        for ((type, ms) in stats.activities) {
                            Spacer(Modifier.weight(ms.toFloat()).fillMaxHeight().background(type.tint))
                        }
                    }
                    for ((type, ms) in stats.activities) {
                        Row(Modifier.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.size(10.dp).background(type.tint, CircleShape))
                            Text(type.label, Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.bodyMedium)
                            Text(duration(ms), style = MaterialTheme.typography.titleSmall)
                        }
                    }
                }
                if (stats.topSongs.isNotEmpty()) StatPanel {
                    Text("Most practiced", style = MaterialTheme.typography.titleLarge)
                    for ((id, ms) in stats.topSongs) {
                        Row(Modifier.padding(top = 14.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(state.song(id)?.title ?: "Removed song", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(duration(ms), style = MaterialTheme.typography.titleSmall)
                        }
                        LinearProgressIndicator(
                            progress = { ms.toFloat() / stats.topSongs.first().second },
                            modifier = Modifier.fillMaxWidth(), color = Palette.Lake, trackColor = Palette.SurfaceHighest,
                        )
                    }
                }
            }
            Text(
                "Time counts while tuning a sounding string, running drills or the metronome, playing video, or using a timer. " +
                    "Count-ins are included. Listening to a pattern and browsing are excluded. Song totals include related drills.",
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
        }
    }
}

@Composable
private fun StatPanel(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(Palette.Surface, MaterialTheme.shapes.large).padding(18.dp), content = content)
}

@Composable
private fun TimeChart(stats: PracticeStats) {
    val bars = stats.bars
    var picked by remember(stats.period) { mutableIntStateOf(bars.lastIndex) }
    val peak = bars.maxOf { it.ms }.coerceAtLeast(1L)
    val date = DateTimeFormatter.ofPattern("MMM d")
    fun label(bar: PracticeStats.Bar): String {
        val range = if (bar.start == bar.end) bar.start.format(date) else "${bar.start.format(date)} – ${bar.end.format(date)}"
        return "$range  ·  ${duration(bar.ms)}"
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label(bars[picked]), color = Palette.Brass, style = MaterialTheme.typography.labelLarge)
        Text(if (stats.period == Period.Week) "Daily" else "Weekly", color = Palette.Muted, style = MaterialTheme.typography.labelMedium)
    }
    val grid = Palette.SurfaceHighest
    Box(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Canvas(Modifier.fillMaxWidth().height(112.dp)) {
            for (i in 0..4) {
                val y = size.height * i / 4
                drawLine(grid, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
            }
        }
        Row {
            bars.forEachIndexed { index, bar ->
                val active = picked == index
                val color = if (active) Palette.Brass else Palette.Amber
                Column(
                    Modifier.weight(1f).selectable(active) { picked = index }.clearAndSetSemantics {
                        contentDescription = label(bar)
                        selected = active
                    },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(Modifier.height(112.dp), contentAlignment = Alignment.BottomCenter) {
                        val fraction = bar.ms.toFloat() / peak
                        Spacer(
                            Modifier.fillMaxWidth(.58f).widthIn(max = 36.dp).height((112 * fraction).coerceAtLeast(3f).dp)
                                .background(if (bar.ms == 0L) Palette.Outline else color, CircleShape),
                        )
                    }
                    val tick = when (stats.period) {
                        Period.Week -> bar.start.format(DateTimeFormatter.ofPattern("EEE"))
                        Period.Month -> bar.start.format(date)
                        Period.Quarter -> if (index % 2 == 0) "" else "${index + 1}"
                    }
                    Text(tick, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium, color = if (active) color else Palette.Muted)
                }
            }
        }
    }
}
