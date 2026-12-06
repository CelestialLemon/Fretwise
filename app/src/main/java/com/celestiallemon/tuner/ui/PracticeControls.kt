package com.celestiallemon.tuner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.celestiallemon.tuner.metronome.MaxBpm
import com.celestiallemon.tuner.metronome.MinBpm
import kotlinx.coroutines.delay

/** Back arrow, a title and a muted subtitle: the header of the standalone practice screens. */
@Composable
fun PracticeHeader(title: String, subtitle: String?, onBack: () -> Unit, actions: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 4.dp).height(56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.labelMedium, color = Palette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        actions()
    }
}

/**
 * A tempo control sized for a hand that's also holding a guitar: big − / + buttons (hold to repeat) around the
 * number, and a row of one-tap presets.
 */
@Composable
fun BpmControl(
    bpm: Int,
    onBpm: (Int) -> Unit,
    modifier: Modifier = Modifier,
    presets: List<Int> = listOf(40, 60, 80, 100, 120),
    caption: String = "BPM",
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            HoldRepeatButton(Icons.Rounded.Remove, "Slower", enabled = bpm > MinBpm) { onBpm(bpm - 1) }
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(120.dp)) {
                Text("$bpm", style = MaterialTheme.typography.displayMedium, maxLines = 1)
                Text(caption, style = MaterialTheme.typography.labelSmall, color = Palette.Muted, maxLines = 1)
            }
            HoldRepeatButton(Icons.Rounded.Add, "Faster", enabled = bpm < MaxBpm) { onBpm(bpm + 1) }
        }
        if (presets.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (p in presets) {
                    val selected = p == bpm
                    Box(
                        Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(CircleShape)
                            .background(if (selected) Palette.Brass else MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable(role = Role.Button, onClickLabel = "Set $p BPM") { onBpm(p) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "$p",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (selected) Palette.Background else Palette.Muted,
                        )
                    }
                }
            }
        }
    }
}

/** A round button that steps once on tap and keeps stepping, faster, while held. */
@Composable
fun HoldRepeatButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    size: Dp = 60.dp,
    onStep: () -> Unit,
) {
    val step by rememberUpdatedState(onStep)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    // Set once holding has started repeating, so letting go doesn't add one more step.
    val repeated = remember { booleanArrayOf(false) }
    LaunchedEffect(pressed, enabled) {
        if (!pressed || !enabled) return@LaunchedEffect
        repeated[0] = false
        delay(450)
        var gap = 120L
        while (true) {
            repeated[0] = true
            step()
            delay(gap)
            gap = (gap * 0.9).toLong().coerceAtLeast(40L)
        }
    }
    Box(
        Modifier
            .size(size)
            .pressScale(interaction, 0.88f)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = if (enabled) 1f else 0.5f))
            .semantics {
                role = Role.Button
                contentDescription = label
            }
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = {
                if (repeated[0]) repeated[0] = false else step()
            }),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = if (enabled) Palette.Bone else Palette.Faint, modifier = Modifier.size(28.dp))
    }
}

/** Formats milliseconds left as m:ss, rounding up so the clock reads 1:00 at the start and 0:00 only at the end. */
fun clockLabel(millis: Long): String {
    val secs = ((millis + 999) / 1000).coerceAtLeast(0)
    return "%d:%02d".format(secs / 60, secs % 60)
}
