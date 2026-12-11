package com.celestiallemon.tuner.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.celestiallemon.tuner.playalong.ChordLibrary
import com.celestiallemon.tuner.playalong.ChordShape
import com.celestiallemon.tuner.playalong.ChordEvent
import com.celestiallemon.tuner.playalong.SongChart
import com.celestiallemon.tuner.practice.clockTime
import com.celestiallemon.tuner.repertoire.Song
import kotlinx.coroutines.delay

/** The display timer pauses between takes. The practice log owns duration persistence. */
class TakeTimer {
    private var start by mutableStateOf<Long?>(null)
    private var previous by mutableLongStateOf(0L)
    val running get() = start != null
    fun elapsed() = previous + (start?.let { SystemClock.elapsedRealtime() - it } ?: 0L)
    fun resume() { if (!running) start = SystemClock.elapsedRealtime() }
    fun pause() {
        previous = elapsed()
        start = null
    }
}

@Composable
fun PlayScreen(
    song: Song?,
    chart: SongChart?,
    timer: TakeTimer,
    done: Boolean,
    onToggleDone: () -> Unit,
    onVideo: () -> Unit,
    onBack: () -> Unit,
) {
    var enlarged by remember(song?.id) { mutableStateOf<ChordShape?>(null) }
    enlarged?.let { shape ->
        AlertDialog(
            onDismissRequest = { enlarged = null },
            title = { Text(shape.name, style = MaterialTheme.typography.headlineLarge) },
            text = { ChordDiagram(shape, Modifier.fillMaxWidth().aspectRatio(.85f), highlighted = true) },
            confirmButton = { TextButton(onClick = { enlarged = null }) { Text("Close") } },
        )
    }
    Column(Modifier.fillMaxSize()) {
        PracticeHeader(song?.title ?: "Free play", song?.artist, onBack) {
            if (song?.hasPlayAlong == true) {
                FilledTonalButton(onClick = onVideo) {
                    Icon(Icons.Rounded.OndemandVideo, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Video")
                }
            }
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (song == null) {
                Box(Modifier.fillMaxWidth().height(170.dp).clip(MaterialTheme.shapes.large)) {
                    GuitarPoster(Modifier.matchParentSize())
                    PickMark(Modifier.align(Alignment.CenterStart).padding(start = 32.dp).size(66.dp))
                }
            }
            SessionClock(timer)
            if (song != null) {
                val details = listOfNotNull(song.capoLabel, song.keyLabel, song.bpm?.let { "$it BPM" }, song.timeSig)
                    .filter(String::isNotBlank).joinToString("   ·   ")
                if (details.isNotBlank()) Text(details, color = Palette.Amber)
                if (song.chords.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (name in song.chords) {
                            val shape = ChordLibrary.find(name)
                            Column(
                                Modifier.clip(MaterialTheme.shapes.small).background(Palette.Surface)
                                    .clickable(enabled = shape != null, onClickLabel = "Enlarge $name") { enlarged = shape }
                                    .padding(8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(name, style = MaterialTheme.typography.titleMedium)
                                shape?.let { ChordDiagram(it, Modifier.size(60.dp, 74.dp), highlighted = true) }
                            }
                        }
                    }
                }
                if (song.notes.isNotBlank()) Text(song.notes, color = Palette.Muted)
                val sections = remember(chart) { chart?.events.orEmpty().progressions() }
                for (section in sections) {
                    Column(Modifier.fillMaxWidth().background(Palette.Surface, MaterialTheme.shapes.medium).padding(16.dp)) {
                        Overline(section.first().section ?: "Song")
                        Spacer(Modifier.height(10.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            for (event in section) {
                                Column(Modifier.widthIn(min = 44.dp)) {
                                    Text(event.c, style = MaterialTheme.typography.titleLarge)
                                    val beats = event.n.toString().removeSuffix(".0")
                                    Text(if (beats == "1") "1 beat" else "$beats beats", color = Palette.Muted, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
        Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
            if (song != null) {
                TextButton(onClick = onToggleDone, modifier = Modifier.fillMaxWidth()) {
                    Icon(if (done) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (done) "Practiced today" else "Mark as practiced")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { if (timer.running) timer.pause() else timer.resume() }, modifier = Modifier.weight(1f).height(58.dp)) {
                    Icon(if (timer.running) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (timer.running) "Pause" else if (timer.elapsed() > 0) "Resume" else "Start timer")
                }
                FilledTonalButton(onClick = onBack, modifier = Modifier.height(58.dp)) { Text("Finish") }
            }
        }
    }
}

/** Keep repetitions and beat lengths here. The player's section picker shows only distinct shapes. */
internal fun List<ChordEvent>.progressions(): List<List<ChordEvent>> {
    val sections = mutableListOf<MutableList<ChordEvent>>()
    for (event in this) {
        if (sections.isEmpty() || !event.section.isNullOrBlank()) sections.add(mutableListOf())
        sections.last().add(event)
    }
    return sections
}

@Composable
private fun SessionClock(timer: TakeTimer) {
    var elapsed by remember(timer, timer.running) { mutableLongStateOf(timer.elapsed()) }
    LaunchedEffect(timer, timer.running) {
        while (timer.running) {
            elapsed = timer.elapsed()
            delay(250)
        }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Overline(if (timer.running) "Timer running" else if (elapsed > 0) "Paused" else "Practice timer")
        Text(clockTime(elapsed), style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
        Text("Time is saved automatically", style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
    }
}
