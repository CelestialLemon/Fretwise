package com.celestiallemon.tuner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.celestiallemon.tuner.playalong.StrumDir
import com.celestiallemon.tuner.repertoire.Song
import com.celestiallemon.tuner.practice.BarLengths
import com.celestiallemon.tuner.practice.PracticePlayhead
import com.celestiallemon.tuner.practice.StarterPatterns
import com.celestiallemon.tuner.practice.StrumFrame
import com.celestiallemon.tuner.practice.StrumGrid
import com.celestiallemon.tuner.practice.StrumPatternStore
import com.celestiallemon.tuner.practice.StrumPlayMode
import com.celestiallemon.tuner.practice.StrummingUiState
import com.celestiallemon.tuner.practice.StrummingViewModel
import com.celestiallemon.tuner.practice.Subdivision
import com.celestiallemon.tuner.practice.strumFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

class StrummingActions(
    val cycle: (Int) -> Unit = {},
    val setSubdivision: (Subdivision) -> Unit = {},
    val setBeats: (Int) -> Unit = {},
    val clear: () -> Unit = {},
    val alternate: () -> Unit = {},
    val open: (StrumGrid) -> Unit = {},
    val newPattern: () -> Unit = {},
    val save: (name: String?, asNew: Boolean) -> Unit = { _, _ -> },
    val rename: (String) -> Unit = {},
    val delete: (StrumGrid) -> Unit = {},
    val setBpm: (Int) -> Unit = {},
    val listen: () -> Unit = {},
    val practice: () -> Unit = {},
    val stop: () -> Unit = {},
    val setClick: (Boolean) -> Unit = {},
    val setGuide: (Boolean) -> Unit = {},
    val dismissPlaybackError: (Long) -> Unit = {},
)

/**
 * Standalone strumming: build a one-bar pattern of downstrokes, upstrokes and rests on an 8th or 16th grid, hear it,
 * then play along with a count-in at any tempo. Patterns are saved on the phone.
 */
@Composable
fun StrummingScreen(
    state: StrummingUiState,
    playhead: () -> PracticePlayhead?,
    actions: StrummingActions,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    messages: Flow<StrummingViewModel.Message> = emptyFlow(),
    song: Song? = null,
    onPlaySong: () -> Unit = {},
) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(messages) {
        messages.collect { m ->
            val result = snackbar.showSnackbar(m.text, actionLabel = if (m.undo != null) "Undo" else null, duration = SnackbarDuration.Short)
            if (result == SnackbarResult.ActionPerformed) m.undo?.invoke()
        }
    }
    LaunchedEffect(state.playbackError, state.session) {
        val error = state.playbackError ?: return@LaunchedEffect
        snackbar.showSnackbar(error, duration = SnackbarDuration.Short)
        actions.dismissPlaybackError(state.session)
    }
    var renaming by remember { mutableStateOf(false) }

    // The playhead drives the highlighted slot, read once per display frame from the audio clock.
    var frame by remember { mutableStateOf(StrumFrame(null, 0, 0, null)) }
    val still = LocalStillFrames.current
    // The editor can change while playing; the loop always maps the playhead with the latest pattern.
    val grid by rememberUpdatedState(state.editor)
    LaunchedEffect(state.mode, state.playingCountIn, still) {
        if (state.mode == StrumPlayMode.Stopped) {
            frame = StrumFrame(null, 0, 0, null)
            return@LaunchedEffect
        }
        if (still) return@LaunchedEffect
        while (true) withInfiniteAnimationFrameNanos { frame = strumFrame(playhead(), grid, state.playingCountIn) }
    }

    // Still frames (screenshots, tests) read the playhead during composition instead.
    val shown = if (still && state.playing) strumFrame(playhead(), state.editor, state.playingCountIn) else frame

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0),
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            PracticeHeader(
                title = "Strumming",
                subtitle = song?.title ?: "Build a pattern, hear it, play along",
                onBack = {
                    actions.stop()
                    onBack()
                },
            ) {
                if (song != null) FilledTonalButton(onClick = onPlaySong) { Text("Play song") }
                IconButton(onClick = actions.newPattern) { Icon(Icons.Rounded.Add, "New pattern") }
            }
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                PatternLibrary(state, actions)
                Spacer(Modifier.height(10.dp))
                EditorCard(state, shown, actions, onRename = { renaming = true }, modifier = Modifier.padding(horizontal = 16.dp))
                Spacer(Modifier.height(12.dp))
                PlayerCard(state, actions, Modifier.padding(horizontal = 16.dp))
                Spacer(Modifier.height(16.dp))
            }
            PlayBar(state, shown, actions, song?.bpm, Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
        }
    }

    if (renaming) {
        RenameDialog(
            initial = state.editor.name,
            onDismiss = { renaming = false },
            onConfirm = {
                renaming = false
                actions.rename(it)
            },
        )
    }
}

@Composable
private fun PatternLibrary(state: StrummingUiState, actions: StrummingActions) {
    Column {
        Overline(
            if (state.saved.isEmpty()) "Starters" else "Your patterns · starters",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 20.dp, top = 4.dp, bottom = 6.dp),
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (p in state.saved + StarterPatterns) {
                val selected = state.source?.id == p.id
                FilterChip(
                    selected = selected,
                    onClick = { actions.open(p) },
                    label = { Text(p.name, maxLines = 1) },
                    leadingIcon = if (p.isStarter) null else ({ Icon(Icons.Rounded.Save, null, Modifier.size(16.dp)) }),
                    modifier = Modifier.height(44.dp),
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                )
            }
        }
    }
}

@Composable
private fun EditorCard(state: StrummingUiState, frame: StrumFrame, actions: StrummingActions, onRename: () -> Unit, modifier: Modifier) {
    val grid = state.editor
    val editing = state.editingSaved
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    val title = when {
                        grid.name.isNotBlank() -> grid.name
                        else -> "New pattern"
                    }
                    Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        when {
                            state.source?.isStarter == true -> "Starter · save to keep your changes"
                            editing == null -> "Not saved yet"
                            state.unsaved -> "Unsaved changes"
                            else -> "Saved"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (editing != null && !state.unsaved) Palette.InTune else Palette.Muted,
                    )
                }
                if (state.source?.isStarter != true) {
                    IconButton(onClick = onRename) { Icon(Icons.Rounded.Edit, "Rename pattern") }
                }
                if (editing != null) {
                    IconButton(onClick = { actions.delete(editing) }) { Icon(Icons.Rounded.Delete, "Delete pattern") }
                }
            }
            Spacer(Modifier.height(12.dp))
            StrumGridEditor(grid, activeSlot = frame.slot, soundingStroke = frame.stroke, onTap = actions.cycle)
            Text(
                "Tap a slot to cycle rest → ↓ → ↑ (↑ first on the in-between slots)",
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Muted,
                modifier = Modifier.padding(top = 8.dp),
            )
            Spacer(Modifier.height(12.dp))
            SegmentedPicker(
                options = Subdivision.entries,
                selected = grid.subdivision,
                label = { if (it == Subdivision.Eighth) "8ths  1 & 2 &" else "16ths  1 e & a" },
                onSelect = actions.setSubdivision,
                height = 48.dp,
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                for (b in BarLengths) {
                    val selected = grid.beats == b
                    Box(
                        Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(CircleShape)
                            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable(role = Role.RadioButton) { actions.setBeats(b) }
                            .semantics { this.selected = selected },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "$b beats",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Palette.Muted,
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = actions.clear, modifier = Modifier.weight(1f).height(48.dp)) { Text("Clear") }
                OutlinedButton(onClick = actions.alternate, modifier = Modifier.weight(1f).height(48.dp)) { Text("All ↓ ↑") }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { actions.save(null, false) },
                    enabled = state.canSave,
                    modifier = Modifier.weight(1f).height(52.dp),
                ) {
                    Icon(Icons.Rounded.Save, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (editing != null) "Save changes" else "Save pattern")
                }
                if (editing != null) {
                    OutlinedButton(
                        onClick = { actions.save(null, true) },
                        enabled = state.loaded && !grid.isSilent && !state.saveBlocked,
                        modifier = Modifier.height(52.dp),
                    ) { Text("Save copy") }
                }
            }
        }
    }
}

/**
 * The pattern as rows of big tap targets, at most two beats of 16ths (or four of 8ths) per row. The [activeSlot] shows
 * [soundingStroke], the stroke that was queued for it and is being heard, even if the slot was edited since.
 */
@Composable
fun StrumGridEditor(grid: StrumGrid, activeSlot: Int?, onTap: (Int) -> Unit, modifier: Modifier = Modifier, soundingStroke: StrumDir? = null) {
    val perRow = 8
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (rowStart in 0 until grid.stepCount step perRow) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (step in rowStart until minOf(rowStart + perRow, grid.stepCount)) {
                    val active = step == activeSlot
                    StrumSlotTile(
                        grid,
                        step,
                        active = active,
                        dir = if (active && soundingStroke != null) soundingStroke else grid.strokes[step],
                        onTap = { onTap(step) },
                        modifier = Modifier.weight(1f),
                    )
                }
                // Keep tiles the same width in a short last row.
                val missing = rowStart + perRow - grid.stepCount
                if (missing > 0 && grid.stepCount > perRow) repeat(missing) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun StrumSlotTile(grid: StrumGrid, step: Int, active: Boolean, dir: StrumDir, onTap: () -> Unit, modifier: Modifier) {
    val onBeat = grid.isOnBeat(step)
    val label = grid.label(step)
    val bg = when {
        active -> Palette.Brass
        onBeat -> MaterialTheme.colorScheme.surfaceContainerHighest
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val ink = when {
        active -> Palette.Background
        dir == StrumDir.Rest -> Palette.Faint
        dir == StrumDir.Down -> Palette.InTune
        else -> Palette.Lake
    }
    val spoken = when (dir) {
        StrumDir.Down -> "down"
        StrumDir.Up -> "up"
        StrumDir.Rest -> "rest"
    }
    Column(
        modifier
            .height(76.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(bg)
            .then(if (onBeat && !active) Modifier.border(1.dp, Palette.Outline, MaterialTheme.shapes.medium) else Modifier)
            .clickable(role = Role.Button, onClickLabel = "Change stroke", onClick = onTap)
            .semantics(mergeDescendants = true) { contentDescription = "Slot ${step + 1}, $label: $spoken" },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.height(36.dp), contentAlignment = Alignment.Center) {
            when (dir) {
                StrumDir.Rest -> Box(Modifier.size(8.dp).clip(CircleShape).background(ink))
                StrumDir.Down, StrumDir.Up -> Text(
                    if (dir == StrumDir.Down) "↓" else "↑",
                    style = MaterialTheme.typography.headlineLarge,
                    color = ink,
                )
            }
        }
        Text(
            label,
            style = if (onBeat) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelMedium,
            color = if (active) Palette.Background else if (onBeat) Palette.Brass else Palette.Muted,
            maxLines = 1,
        )
    }
}

private fun strumStatus(state: StrummingUiState, frame: StrumFrame): String = when {
    state.mode == StrumPlayMode.Stopped -> "Listen first, then play along"
    frame.countInBeat > 0 -> "Count-in ${frame.countInBeat} of ${state.editor.beats}"
    state.mode == StrumPlayMode.Listen -> "Listening · bar ${frame.bar}"
    else -> "Play along · bar ${frame.bar}"
}

@Composable
private fun PlayerCard(state: StrummingUiState, actions: StrummingActions, modifier: Modifier) {
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (state.playing) "Sound mix" else "Listen first, then play along",
                style = MaterialTheme.typography.titleMedium,
                color = Palette.Muted,
            )
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToggleChip("Click", state.click, actions.setClick, Modifier.weight(1f))
                ToggleChip("Guide strums", state.guide, actions.setGuide, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ToggleChip(label: String, on: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier) {
    FilterChip(
        selected = on,
        onClick = { onChange(!on) },
        label = { Text(label, modifier = Modifier.fillMaxWidth(), maxLines = 1) },
        modifier = modifier.height(44.dp),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    )
}

/** Status (while playing), tempo, then Listen / Play along (or one big Stop). Pinned at the bottom, within thumb reach. */
@Composable
private fun PlayBar(state: StrummingUiState, frame: StrumFrame, actions: StrummingActions, songBpm: Int?, modifier: Modifier) {
    Column(modifier.fillMaxWidth()) {
        if (state.playing) {
            Text(
                strumStatus(state, frame),
                style = MaterialTheme.typography.titleMedium,
                color = Palette.Brass,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 6.dp),
            )
        }
        val presets = listOf(40, 60, 80, 100, 120)
        TempoBar(
            state.bpm, actions.setBpm,
            caption = when {
                frame.audibleBpm != null -> "BPM · playing ${frame.audibleBpm}"
                songBpm != null -> "BPM · song $songBpm"
                else -> "BPM"
            },
            presets = if (songBpm == null || songBpm in presets) presets else (presets.dropLast(1) + songBpm).sorted(),
        )
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.playing) {
                Button(
                    onClick = actions.stop,
                    modifier = Modifier.weight(1f).height(64.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.onSurface, contentColor = MaterialTheme.colorScheme.background),
                ) {
                    Icon(Icons.Rounded.Stop, null, Modifier.size(24.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Stop", style = MaterialTheme.typography.titleMedium)
                }
            } else {
                OutlinedButton(onClick = actions.listen, modifier = Modifier.weight(1f).height(64.dp)) {
                    Icon(Icons.Rounded.Hearing, null, Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Listen", style = MaterialTheme.typography.titleMedium)
                }
                Button(onClick = actions.practice, modifier = Modifier.weight(1f).height(64.dp)) {
                    Icon(Icons.Rounded.PlayArrow, null, Modifier.size(24.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Play along", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}

@Composable
private fun RenameDialog(initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Name this pattern") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(StrumPatternStore.MaxNameLength) },
                singleLine = true,
                placeholder = { Text("e.g. Campfire strum") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onConfirm(text) }),
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(text) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
