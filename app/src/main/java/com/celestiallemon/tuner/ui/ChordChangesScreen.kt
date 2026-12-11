package com.celestiallemon.tuner.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.ClearAll
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.celestiallemon.tuner.metronome.MaxBpm
import com.celestiallemon.tuner.metronome.MinBpm
import com.celestiallemon.tuner.playalong.ChartLoop
import com.celestiallemon.tuner.playalong.ChordLibrary
import com.celestiallemon.tuner.practice.ChordChangePresets
import com.celestiallemon.tuner.practice.ChordChangesUiState
import com.celestiallemon.tuner.practice.ChordDrillFrame
import com.celestiallemon.tuner.practice.ChordDrillResult
import com.celestiallemon.tuner.practice.ChordDrillSeconds
import com.celestiallemon.tuner.practice.DrillPhase
import com.celestiallemon.tuner.practice.MaxChordChanges
import com.celestiallemon.tuner.practice.PracticePlayhead
import com.celestiallemon.tuner.practice.changesIn
import com.celestiallemon.tuner.practice.moveChordAt
import com.celestiallemon.tuner.practice.chordDrillFrame
import com.celestiallemon.tuner.practice.isPlayableLoop

class ChordChangesActions(
    /** Adds a chord at the end of the loop, even if it's already in it. */
    val add: (String) -> Unit = {},
    /** Takes the chord at an index out of the loop. */
    val removeAt: (Int) -> Unit = {},
    val removeLast: () -> Unit = {},
    val clear: () -> Unit = {},
    val undoClear: () -> Unit = {},
    /** Moves the chord at an index one place earlier (-1) or later (+1) in the loop. */
    val move: (Int, Int) -> Unit = { _, _ -> },
    val setChords: (List<String>) -> Unit = {},
    val setBpm: (Int) -> Unit = {},
    val start: () -> Unit = {},
    val stop: () -> Unit = {},
    val dismissResult: () -> Unit = {},
)

/** The song a chord-changes loop is for, as the screen shows it. Its chords are the view model's palette. */
data class SongChordInfo(
    val title: String,
    /** Capo and key, e.g. "Capo 2 · Key of G". Blank when unknown. */
    val details: String = "",
    /** The song's own loops, from its chart. */
    val loops: List<ChartLoop> = emptyList(),
    /** Whether there's a play-along to hand over to. */
    val canPlay: Boolean = false,
)

/**
 * 1-minute chord changes, for one [song] or free. Build a loop of chords (the same one can go in more than once, to
 * hold it) and pick a tempo; after a one-bar count-in the chord changes on every beat for exactly one minute, cycling
 * through the loop in order. A song offers its own chords, with diagrams, and the loops its chart comes with. Nothing to
 * tap and no microphone: the screen shows the chord to play now and the next one, all driven by the audio playhead.
 */
@Composable
fun ChordChangesScreen(
    state: ChordChangesUiState,
    playhead: () -> PracticePlayhead?,
    actions: ChordChangesActions,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    song: SongChordInfo? = null,
    onPlaySong: () -> Unit = {},
    onStrum: (() -> Unit)? = null,
) {
    Column(modifier.fillMaxSize()) {
        PracticeHeader(
            title = song?.title ?: "Chord changes",
            subtitle = if (song == null) "1 minute · a chord on every beat" else listOf("Chord changes", song.details).filter { it.isNotBlank() }.joinToString(" · "),
            onBack = {
                actions.stop()
                onBack()
            },
        ) {
            if (song?.canPlay == true) {
                FilledTonalButton(
                    onClick = {
                        actions.stop()
                        onPlaySong()
                    },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.PlayCircle, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Play song", maxLines = 1)
                }
            }
        }
        val result = state.result
        when {
            state.running -> DrillStage(state, playhead, actions, Modifier.weight(1f))
            result != null -> DrillSummary(result, state, actions, Modifier.weight(1f), onStrum)
            else -> DrillSetup(state, song, actions, Modifier.weight(1f))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DrillSetup(state: ChordChangesUiState, song: SongChordInfo?, actions: ChordChangesActions, modifier: Modifier) {
    Column(modifier.fillMaxWidth()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            LoopHeader(state, actions)
            Spacer(Modifier.height(8.dp))
            // The selection is a place in the loop, since the same chord can be in it more than once. It holds for the
            // loop it was made in: clearing, adding, or picking another loop drops it.
            var selected by remember(state.songId) { mutableStateOf<Pair<Int, List<String>>?>(null) }
            val picked = selected?.takeIf { (_, loop) -> loop == state.chords }?.first
            // Gone for good, or an Undo or a rebuilt loop would bring it back.
            LaunchedEffect(state.chords) { if (selected?.second != state.chords) selected = null }
            if (state.chords.isEmpty()) {
                EmptyLoop()
            } else {
                LoopRow(state.chords, current = null, selected = picked, onSelect = { selected = if (picked == it) null else it to state.chords })
            }
            if (picked != null) {
                LoopEditBar(
                    chord = state.chords[picked],
                    index = picked,
                    size = state.chords.size,
                    onMove = { delta ->
                        actions.move(picked, delta)
                        selected = (picked + delta).coerceIn(0, state.chords.lastIndex) to moveChordAt(state.chords, picked, delta)
                    },
                    onRemove = {
                        actions.removeAt(picked)
                        selected = null
                    },
                )
            } else {
                Text(
                    loopHint(state.chords),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                    modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                )
            }

            if (song == null) {
                LoopPicks("Quick picks", ChordChangePresets.map { null to it }, state.chords, actions.setChords)
            } else if (song.loops.isNotEmpty()) {
                LoopPicks("From the song", song.loops.map { it.name.ifBlank { null } to it.chords }, state.chords, actions.setChords)
            }

            Spacer(Modifier.height(14.dp))
            val full = state.chords.size >= MaxChordChanges
            // A song's handful of chords get their diagrams; free practice (or a song without chords) gets the whole library.
            val songChords = state.songId != null && state.palette.isNotEmpty() && state.palette != ChordLibrary.allNames
            Overline(
                if (songChords) "Chords in this song · tap to add" else "All chords · tap to add",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                maxItemsInEachRow = 4,
            ) {
                val names = if (songChords) state.palette else ChordLibrary.allNames
                for (name in names) {
                    val count = state.chords.count { it == name }
                    if (songChords) {
                        ChordCard(name, count, full, onAdd = { actions.add(name) })
                    } else {
                        ChordTile(name, count, full, onAdd = { actions.add(name) })
                    }
                }
                // Keeps the last row's cards the same width as the others.
                if (songChords) repeat((4 - names.size % 4) % 4) { Spacer(Modifier.weight(1f)) }
            }

            Spacer(Modifier.height(16.dp))
        }

        // Tempo and Start stay pinned at the bottom, within thumb reach, however long the chord list is.
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            TempoBar(state.bpm, actions.setBpm, caption = "BPM · one chord per beat")
            Spacer(Modifier.height(10.dp))
            if (state.failed) {
                Text(
                    "Couldn't play sound on this device just now. Try again.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Danger,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            Button(
                onClick = actions.start,
                enabled = state.canStart,
                modifier = Modifier.fillMaxWidth().height(64.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            ) {
                Icon(Icons.Rounded.PlayArrow, null, Modifier.size(26.dp))
                Spacer(Modifier.width(8.dp))
                Text("Start 1-minute drill", style = MaterialTheme.typography.titleMedium)
            }
            Text(
                "4-beat count-in, then ${changesIn(state.chords, state.bpm.toLong())} changes in ${ChordDrillSeconds}s",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.Muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )
        }
    }
}

/**
 * The chosen chords in loop order. [current] highlights the live one. With [onSelect], tapping a chord selects it
 * ([selected]) so it can be moved or taken out.
 */
@Composable
private fun LoopRow(
    chords: List<String>,
    current: Int?,
    modifier: Modifier = Modifier,
    selected: Int? = null,
    onSelect: ((Int) -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        chords.forEachIndexed { i, name ->
            val live = current == i
            val isSelected = selected == i
            Row(
                Modifier
                    .height(48.dp)
                    .clip(CircleShape)
                    .background(if (live || isSelected) Palette.Brass else MaterialTheme.colorScheme.primaryContainer)
                    .then(
                        if (onSelect != null) {
                            Modifier
                                .clickable(role = Role.Button, onClickLabel = "Move or remove $name") { onSelect(i) }
                                .semantics { stateDescription = if (isSelected) "Selected, position ${i + 1}" else "Position ${i + 1}" }
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleLarge,
                    color = if (live || isSelected) Palette.Background else MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            if (i < chords.lastIndex) Text("→", color = Palette.Faint, style = MaterialTheme.typography.titleMedium)
        }
        Text("↺", color = Palette.Faint, style = MaterialTheme.typography.titleMedium)
    }
}

/** "Your loop" with its length, and the buttons to take the last chord off or clear it all (or undo that). */
@Composable
private fun LoopHeader(state: ChordChangesUiState, actions: ChordChangesActions) {
    Row(Modifier.fillMaxWidth().padding(top = 2.dp, start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        val n = state.chords.size
        Overline(
            if (n == 0) "Your loop" else "Your loop · $n ${if (n == 1) "chord" else "chords"}",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = actions.removeLast, enabled = n > 0) {
            Icon(Icons.AutoMirrored.Rounded.Backspace, "Remove the last chord")
        }
        if (n == 0 && state.cleared != null) {
            TextButton(onClick = actions.undoClear) {
                Icon(Icons.AutoMirrored.Rounded.Undo, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Undo clear")
            }
        } else {
            TextButton(onClick = actions.clear, enabled = n > 0) {
                Icon(Icons.Rounded.ClearAll, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Clear")
            }
        }
    }
}

private fun loopHint(loop: List<String>): String = when {
    loop.isEmpty() -> "Tap chords below to add them in the order you'll play them."
    !isPlayableLoop(loop) -> "Add at least two different chords. A chord can go in more than once."
    else -> "Tap a chord in your loop to move or remove it. Repeat a chord to hold it for another beat."
}

/** Where the loop goes while it's empty. */
@Composable
private fun EmptyLoop() {
    Box(
        Modifier
            .fillMaxWidth()
            .height(48.dp)
            .border(1.dp, Palette.Outline, CircleShape)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text("Empty: add chords to build a loop", style = MaterialTheme.typography.bodyMedium, color = Palette.Faint)
    }
}

/**
 * Ready-made loops to start from: the song's (named) or free practice's quick picks. The one that matches the loop is
 * highlighted. [loops] pairs a name (or null) with its chords.
 */
@Composable
private fun LoopPicks(title: String, loops: List<Pair<String?, List<String>>>, current: List<String>, onPick: (List<String>) -> Unit) {
    Spacer(Modifier.height(14.dp))
    Overline(title, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp))
    Spacer(Modifier.height(8.dp))
    // Named loops get a card shape with room for the name; the row keeps one shape either way.
    val shape = if (loops.any { it.first != null }) MaterialTheme.shapes.medium else CircleShape
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((name, chords) in loops) {
            val selected = chords == current
            val order = chords.joinToString(if (chords.size == 2) " ↔ " else " → ")
            Column(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(shape)
                    .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh)
                    .clickable(role = Role.Button, onClickLabel = "Practice this loop") { onPick(chords) }
                    .semantics { if (selected) stateDescription = "Your loop" }
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                if (name != null) {
                    Text(
                        name,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Palette.Muted,
                        maxLines = 1,
                    )
                }
                Text(
                    order,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Palette.Bone,
                    maxLines = 1,
                )
            }
        }
    }
}

/** One of a song's chords to add, with its diagram. [count] is how many times it's already in the loop. */
@Composable
private fun RowScope.ChordCard(name: String, count: Int, full: Boolean, onAdd: () -> Unit) {
    val inLoop = count > 0
    val shape = ChordLibrary.find(name)
    Column(
        Modifier
            .weight(1f)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .border(if (inLoop) 1.5.dp else 1.dp, if (inLoop) Palette.Brass else Palette.Outline.copy(alpha = 0.5f), MaterialTheme.shapes.medium)
            .clickable(enabled = !full, role = Role.Button, onClickLabel = "Add $name to the loop", onClick = onAdd)
            .semantics {
                stateDescription = when (count) {
                    0 -> "Not in loop"
                    1 -> "In loop once"
                    else -> "In loop $count times"
                }
            }
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                name,
                style = MaterialTheme.typography.titleMedium,
                color = when {
                    inLoop -> Palette.Brass
                    full -> Palette.Faint
                    else -> Palette.Bone
                },
                maxLines = 1,
            )
            if (count > 1) Text(" ×$count", style = MaterialTheme.typography.labelSmall, color = Palette.Brass)
        }
        Spacer(Modifier.height(4.dp))
        if (shape != null) {
            ChordDiagram(shape = shape, highlighted = inLoop, modifier = Modifier.fillMaxWidth().aspectRatio(100f / 118f))
        } else {
            Box(Modifier.fillMaxWidth().aspectRatio(100f / 118f), contentAlignment = Alignment.Center) {
                Text("No diagram", style = MaterialTheme.typography.labelSmall, color = Palette.Faint, textAlign = TextAlign.Center)
            }
        }
    }
}

/** One chord to add. [count] is how many times it's already in the loop. */
@Composable
private fun RowScope.ChordTile(name: String, count: Int, full: Boolean, onAdd: () -> Unit) {
    val inLoop = count > 0
    Box(
        Modifier
            .weight(1f)
            .height(56.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(if (inLoop) Palette.Brass else MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(enabled = !full, role = Role.Button, onClickLabel = "Add $name to the loop", onClick = onAdd)
            .semantics {
                stateDescription = when (count) {
                    0 -> "Not in loop"
                    1 -> "In loop once"
                    else -> "In loop $count times"
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name,
            style = MaterialTheme.typography.titleLarge,
            color = when {
                inLoop -> Palette.Background
                full -> Palette.Faint
                else -> Palette.Bone
            },
        )
        if (count > 1) {
            Text(
                "×$count",
                style = MaterialTheme.typography.labelSmall,
                color = Palette.Background.copy(alpha = 0.7f),
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 8.dp),
            )
        }
    }
}

/** Move earlier / later / remove for the chord selected in the loop: one tap per move. */
@Composable
private fun LoopEditBar(chord: String, index: Int, size: Int, onMove: (Int) -> Unit, onRemove: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedButton(
            onClick = { onMove(-1) },
            enabled = index > 0,
            modifier = Modifier.weight(1f).height(48.dp).semantics { contentDescription = "Move $chord earlier" },
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, null, Modifier.size(20.dp))
            Text("Earlier", maxLines = 1)
        }
        OutlinedButton(
            onClick = { onMove(1) },
            enabled = index < size - 1,
            modifier = Modifier.weight(1f).height(48.dp).semantics { contentDescription = "Move $chord later" },
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) {
            Text("Later", maxLines = 1)
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp))
        }
        OutlinedButton(
            onClick = onRemove,
            modifier = Modifier.weight(1f).height(48.dp).semantics { contentDescription = "Remove $chord" },
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) {
            Icon(Icons.Rounded.Close, null, Modifier.size(18.dp))
            Text("Remove", maxLines = 1)
        }
    }
}

@Composable
private fun DrillStage(state: ChordChangesUiState, playhead: () -> PracticePlayhead?, actions: ChordChangesActions, modifier: Modifier) {
    val chords = state.drillChords.ifEmpty { state.chords }
    var frame by remember { mutableStateOf(chordDrillFrame(playhead(), chords)) }
    val still = LocalStillFrames.current
    // Everything on stage follows the audio playhead, read once per display frame.
    LaunchedEffect(chords, still) {
        if (still) return@LaunchedEffect
        while (true) withInfiniteAnimationFrameNanos { frame = chordDrillFrame(playhead(), chords) }
    }
    // Still frames (screenshots, tests) read the playhead during composition instead.
    val f = if (still) chordDrillFrame(playhead(), chords) else frame
    Column(
        modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Time left and tempo.
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    clockLabel(f.remainingMillis),
                    style = MaterialTheme.typography.displaySmall,
                    modifier = Modifier.semantics { contentDescription = "Time left ${clockLabel(f.remainingMillis)}" },
                )
                Text(
                    if (f.phase == DrillPhase.Active) "${f.changes} changes" else "Count-in",
                    style = MaterialTheme.typography.labelMedium,
                    color = Palette.Muted,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("${f.audibleBpm ?: state.bpm}", style = MaterialTheme.typography.headlineLarge, color = Palette.Brass)
                Text("BPM", style = MaterialTheme.typography.labelSmall, color = Palette.Muted)
            }
        }
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(
            progress = { 1f - f.remainingMillis / (ChordDrillSeconds * 1000f) },
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
            color = Palette.Brass,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        )
        Spacer(Modifier.height(12.dp))

        // The chord to play now, as big as it gets.
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            if (f.phase == DrillPhase.Active && f.current != null) {
                CurrentChord(chords[f.current], f)
            } else {
                CountIn(f, chords.first())
            }
        }

        // Up next: the next chord, or on the last beat of the minute, the finish.
        val nextName = chords[f.next.coerceIn(0, chords.lastIndex)]
        Surface(
            Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Row(Modifier.height(116.dp).padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (f.phase == DrillPhase.Active && f.finalBeat) {
                    Column(Modifier.weight(1f)) {
                        Overline("Last beat", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            "Finish",
                            style = MaterialTheme.typography.displaySmall,
                            color = Palette.Brass,
                            modifier = Modifier.semantics { contentDescription = "Last beat, then finish" },
                        )
                    }
                    Icon(Icons.Rounded.Flag, null, tint = Palette.Brass, modifier = Modifier.size(48.dp))
                } else {
                    Column(Modifier.weight(1f)) {
                        val hold = f.phase == DrillPhase.Active && f.current != null && chords[f.current] == nextName
                        Overline(
                            when {
                                hold -> "Next beat · hold"
                                f.phase == DrillPhase.Active -> "Next beat"
                                else -> "First chord"
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            nextName,
                            style = MaterialTheme.typography.displaySmall,
                            color = Palette.Bone,
                            modifier = Modifier.semantics { contentDescription = "Next chord $nextName" },
                        )
                    }
                    ChordDiagramByName(nextName, Modifier.size(width = 78.dp, height = 92.dp))
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        LoopRow(chords, current = f.current)
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            HoldRepeatButton(Icons.Rounded.Remove, "Slower", enabled = state.bpm > MinBpm, size = 56.dp) {
                actions.setBpm(state.bpm - 1)
            }
            Button(
                onClick = actions.stop,
                modifier = Modifier.weight(1f).height(64.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.onSurface, contentColor = MaterialTheme.colorScheme.background),
            ) {
                Icon(Icons.Rounded.Stop, null, Modifier.size(24.dp))
                Spacer(Modifier.width(8.dp))
                Text("Stop", style = MaterialTheme.typography.titleMedium)
            }
            HoldRepeatButton(Icons.Rounded.Add, "Faster", enabled = state.bpm < MaxBpm, size = 56.dp) {
                actions.setBpm(state.bpm + 1)
            }
        }
    }
}

@Composable
private fun ChordDiagramByName(name: String, modifier: Modifier) {
    val shape = ChordLibrary.find(name)
    if (shape != null) ChordDiagram(shape = shape, modifier = modifier, highlighted = false)
    else Box(modifier)
}

@Composable
private fun CurrentChord(name: String, f: ChordDrillFrame) {
    // The pulse is brightest on the beat and fades through it, from the same playhead as the click.
    val pulse = 1f - f.beatFraction
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .size(26.dp)
                    .scale(0.7f + 0.5f * pulse)
                    .graphicsLayer { alpha = 0.25f + 0.75f * pulse }
                    .clip(CircleShape)
                    .background(Palette.Brass),
            )
        }
        Spacer(Modifier.height(4.dp))
        AnimatedContent(
            targetState = name to f.changes,
            transitionSpec = { fadeIn(Motion.effects(60)) togetherWith fadeOut(Motion.effects(60)) },
            label = "currentChord",
        ) { (chord, _) ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    chord,
                    fontSize = 104.sp,
                    lineHeight = 108.sp,
                    fontFamily = Display,
                    fontWeight = FontWeight.Medium,
                    color = Palette.Brass,
                    modifier = Modifier.semantics { contentDescription = "Play $chord" },
                )
                val shape = ChordLibrary.find(chord)
                if (shape != null) {
                    ChordDiagram(shape = shape, modifier = Modifier.size(width = 150.dp, height = 176.dp), highlighted = true)
                }
            }
        }
    }
}

@Composable
private fun CountIn(f: ChordDrillFrame, first: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Overline("Get ready", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            for (beat in 1..4) {
                val on = beat == f.countInBeat
                val done = beat < f.countInBeat
                Box(
                    Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                on -> Palette.Brass
                                done -> Palette.Brass.copy(alpha = 0.35f)
                                else -> MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                        )
                        .border(1.dp, Palette.Outline, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "$beat",
                        style = MaterialTheme.typography.headlineLarge,
                        color = if (on) Palette.Background else Palette.Bone,
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            if (f.countInBeat == 0) "Starting…" else "Count-in ${f.countInBeat} of 4",
            style = MaterialTheme.typography.titleMedium,
            color = Palette.Muted,
            modifier = Modifier.semantics { contentDescription = "Count-in beat ${f.countInBeat}" },
        )
        Text("Start on $first", style = MaterialTheme.typography.headlineMedium, color = Palette.Bone, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun DrillSummary(result: ChordDrillResult, state: ChordChangesUiState, actions: ChordChangesActions, modifier: Modifier, onStrum: (() -> Unit)?) {
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(24.dp))
        Overline("Minute done", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        Text("${result.changes}", fontSize = 96.sp, lineHeight = 100.sp, fontFamily = Display, color = Palette.Brass)
        Text("chord changes in 1:00 ${result.tempoLabel}", style = MaterialTheme.typography.titleMedium, color = Palette.Bone, textAlign = TextAlign.Center)
        if (!result.steadyTempo) {
            Text(
                "The tempo changed during the minute.",
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        Spacer(Modifier.height(16.dp))
        LoopRow(result.chords, current = null)
        if (onStrum != null) {
            Spacer(Modifier.height(16.dp))
            FilledTonalButton(onClick = onStrum, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text("Next · Strumming")
            }
        }
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = actions.start,
            modifier = Modifier.fillMaxWidth().height(64.dp),
        ) {
            Icon(Icons.Rounded.Refresh, null, Modifier.size(24.dp))
            Spacer(Modifier.width(8.dp))
            Text("Go again at ${state.bpm} BPM", style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = {
                    actions.setBpm(state.bpm + 5)
                    actions.start()
                },
                enabled = state.bpm < MaxBpm,
                modifier = Modifier.weight(1f).height(56.dp),
            ) { Text("+5 BPM & go") }
            OutlinedButton(onClick = actions.dismissResult, modifier = Modifier.weight(1f).height(56.dp)) { Text("Change chords") }
        }
        Spacer(Modifier.height(16.dp))
    }
}
