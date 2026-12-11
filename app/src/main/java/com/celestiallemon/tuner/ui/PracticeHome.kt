package com.celestiallemon.tuner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.celestiallemon.tuner.practice.*
import com.celestiallemon.tuner.repertoire.RepertoireUiState
import com.celestiallemon.tuner.repertoire.Song

val ActivityType.tint: Color
    get() = when (this) {
        ActivityType.Tuning -> Palette.InTune
        ActivityType.Chords -> Palette.Brass
        ActivityType.Strumming -> Palette.Lake
        ActivityType.Song -> Palette.Amber
        ActivityType.Metronome -> Color(0xFF80CAF8)
        ActivityType.Free -> Color(0xFFFF91AD)
    }

@Composable
fun PracticeHome(
    state: RepertoireUiState,
    song: Song?,
    history: PracticeHistory,
    tuning: String,
    pattern: StrumGrid,
    onSelect: (Song?) -> Unit,
    onStats: () -> Unit,
    onSongs: () -> Unit,
    onTune: () -> Unit,
    onChords: () -> Unit,
    onStrum: () -> Unit,
    onPlay: () -> Unit,
    onFree: () -> Unit,
    onMetronome: () -> Unit,
    metronomePlaying: Boolean = false,
) {
    var selecting by remember { mutableStateOf(false) }
    val today = state.today
    val streak = history.streak(today)
    val daily = history.filterKeys { it.day == today }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 20.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            PickMark(Modifier.size(32.dp))
            Spacer(Modifier.width(8.dp))
            Text("Fretwise", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            TextButton(onClick = onStats) {
                Icon(if (streak > 0) Icons.Rounded.LocalFireDepartment else Icons.Rounded.BarChart, null, Modifier.size(20.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (streak > 0) "$streak day streak" else "View stats")
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large)) {
            GuitarPoster(Modifier.matchParentSize())
            // Reserve the right half for the instrument, including when the clock gains an hour digit.
            val scale = minOf(1f, maxWidth.value / 356f / LocalDensity.current.fontScale)
            Column(Modifier.fillMaxWidth(.5f).padding(start = 20.dp, top = 17.dp, bottom = 16.dp)) {
                Overline("Today's practice", color = Palette.Background)
                val time = clockTime(daily.values.sum())
                Text(
                    time, color = Palette.Background, style = MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.Bold, fontSize = (if (time.length > 5) 35.sp else 50.sp) * scale,
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = onFree, colors = ButtonDefaults.buttonColors(Palette.Background, Palette.Bone),
                    contentPadding = PaddingValues(horizontal = 16.dp * scale),
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Free play")
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Your routine", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = onMetronome) {
                if (metronomePlaying) PlayingDot() else Icon(Icons.Rounded.Metronome, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Metronome")
            }
        }
        Surface(
            onClick = { if (state.songs.isEmpty()) onSongs() else selecting = true },
            shape = MaterialTheme.shapes.medium, color = Palette.SurfaceHigh, contentColor = Palette.Bone,
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Overline("Focus song")
                    Text(
                        when {
                            !state.loaded -> "Loading songs…"
                            song != null -> song.title
                            state.songs.isEmpty() -> "Add a song"
                            else -> "Choose a song"
                        },
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleLarge,
                    )
                    val details = listOfNotNull(song?.artist, song?.capoLabel, song?.bpm?.let { "$it BPM" })
                        .filter(String::isNotBlank).joinToString("  ·  ")
                    if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
                }
                Icon(Icons.Rounded.ExpandMore, "Change focus song", Modifier.padding(start = 8.dp))
            }
        }
        Spacer(Modifier.height(10.dp))
        Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(Palette.Surface)) {
            fun duration(type: ActivityType) = daily[PracticeKey(today, PracticeFocus(type, song?.id))]
            RoutineStep(ActivityType.Tuning, Icons.Rounded.GraphicEq, "Tune up", tuning, daily[PracticeKey(today, PracticeFocus(ActivityType.Tuning))], onTune)
            val chords = song?.chords.orEmpty().joinToString("  ·  ")
            RoutineStep(ActivityType.Chords, Icons.Rounded.GridOn, "Chord changes", chords.ifBlank { "1-minute drill" }, duration(ActivityType.Chords), onChords)
            RoutineStep(ActivityType.Strumming, Icons.Rounded.ImportExport, "Strumming",
                pattern.name.ifBlank { pattern.strokeCode().replace('D', '↓').replace('U', '↑').replace('-', '·').toList().joinToString(" ") },
                duration(ActivityType.Strumming), onStrum)
            RoutineStep(
                ActivityType.Song, Icons.Rounded.PlayCircle, "Play song", song?.title ?: "Choose from your songs",
                duration(ActivityType.Song),
            ) {
                when {
                    song != null -> onPlay()
                    state.songs.isEmpty() -> onSongs()
                    else -> selecting = true
                }
            }
        }
    }
    if (selecting) FocusSheet(state, song, onDismiss = { selecting = false }) {
        selecting = false
        onSelect(it)
    }
}

@Composable
private fun RoutineStep(
    type: ActivityType, icon: ImageVector, title: String, detail: String, ms: Long?, onClick: () -> Unit,
) {
    if (type != ActivityType.Tuning) HorizontalDivider(Modifier.padding(start = 72.dp), color = Palette.SurfaceHighest)
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 73.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp).background(type.tint.copy(alpha = .14f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = type.tint)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = Palette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (ms != null && ms >= 1000) Text(clockTime(ms), style = MaterialTheme.typography.labelMedium, color = type.tint)
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Palette.Faint)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FocusSheet(state: RepertoireUiState, selected: Song?, onDismiss: () -> Unit, choose: (Song?) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Text("Focus song", Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.headlineMedium)
        val picks = state.todaySongs.map { it.second }
        LazyColumn(Modifier.padding(vertical = 12.dp)) {
            item {
                ListItem(
                    headlineContent = { Text("No song · free practice") },
                    leadingContent = { Icon(Icons.Rounded.MusicOff, null) },
                    modifier = Modifier.clickable { choose(null) },
                )
            }
            for ((label, songs) in listOf("Today's set" to picks, "More songs" to (state.songs - picks.toSet()).sortedBy { it.title.lowercase() })) {
                if (songs.isEmpty()) continue
                item { Overline(label, Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) }
                items(songs, key = { it.id }) { song ->
                    ListItem(
                        headlineContent = { Text(song.title) },
                        supportingContent = { Text(song.artist) },
                        leadingContent = { LevelBadge(song.level) },
                        trailingContent = { if (selected == song) Icon(Icons.Rounded.Check, "Selected", tint = Palette.Brass) },
                        modifier = Modifier.clickable { choose(song) },
                    )
                }
            }
        }
    }
}
