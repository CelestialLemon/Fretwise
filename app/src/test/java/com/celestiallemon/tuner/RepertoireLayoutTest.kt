package com.celestiallemon.tuner

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celestiallemon.tuner.repertoire.Level
import com.celestiallemon.tuner.repertoire.RepertoireUiState
import com.celestiallemon.tuner.repertoire.Song
import com.celestiallemon.tuner.repertoire.planDay
import com.celestiallemon.tuner.ui.AppShell
import com.celestiallemon.tuner.ui.FretwiseTheme
import com.celestiallemon.tuner.ui.LocalStillFrames
import com.celestiallemon.tuner.ui.Palette
import com.celestiallemon.tuner.ui.RepertoireActions
import com.celestiallemon.tuner.ui.RepertoireScreen
import com.celestiallemon.tuner.ui.Tab
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [36], qualifiers = "w392dp-h850dp-xxhdpi")
class RepertoireLayoutTest {
    @get:Rule val compose = createComposeRule()

    private val today = LocalDate.of(2026, 11, 13)

    private fun sample(id: String, title: String, artist: String, level: Level, bpm: Int?, vararg practiced: String) =
        Song(id, title, artist, bpm, level = level, levelSince = id.hashCode().toLong(), addedAt = 0, practiced = practiced.toList())

    private fun sampleState(): RepertoireUiState {
        val songs = listOf(
            sample("1", "Mine", "Taylor Swift", Level.L1, 121).copy(chartId = "mine", capoLabel = "No capo", chords = listOf("C", "G", "D", "Em")),
            sample("2", "Love Story", "Taylor Swift", Level.L1, 119, "2026-11-10").copy(chartId = "love_story", capoLabel = "Capo 2"),
            sample("3", "Dust in the Wind", "Kansas", Level.L1, null, "2026-11-12"),
            sample("4", "Romanza", "Anonymous", Level.L1, 60, "2026-11-11"),
            sample("5", "Wish You Were Here", "Pink Floyd", Level.L2, 60, "2026-11-08", "2026-11-13"),
            sample("6", "Hotel California", "Eagles", Level.L3, 74, "2026-11-09"),
            sample("7", "Wonderwall", "Oasis", Level.Memory, 87, "2026-10-01"),
            sample("8", "Horse with No Name", "America", Level.Memory, 123, "2026-11-01"),
        )
        return RepertoireUiState(loaded = true, songs = songs, today = today, plan = planDay(today, songs, null))
    }

    private fun assertNoTextTruncation(vararg labels: String, maxLinesAllowed: Int = 2) {
        for (label in labels) {
            val node = compose.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode()
            val results = mutableListOf<TextLayoutResult>()
            val action = node.config[SemanticsActions.GetTextLayoutResult].action
            assertTrue("expected layout result for '$label'", action?.invoke(results) == true && results.isNotEmpty())
            val r = results.first()
            assertFalse("'$label' overflowed vertically (size=${r.size}, lines=${r.lineCount})", r.didOverflowHeight)
            assertTrue("'$label' exceeded $maxLinesAllowed line(s) (lines=${r.lineCount})", r.lineCount <= maxLinesAllowed)
            assertFalse(
                "'$label' was ellipsized (lines=${r.lineCount}, ellip=${(0 until r.lineCount).map { r.isLineEllipsized(it) }})",
                (0 until r.lineCount).any { r.isLineEllipsized(it) },
            )
            val visibleEnd = r.getLineEnd(r.lineCount - 1, visibleEnd = true)
            assertTrue("'$label' only showed $visibleEnd of ${label.length} chars", visibleEnd == label.length)
            for (line in 0 until r.lineCount) {
                assertTrue(
                    "'$label' line $line clipped horizontally (lineRight=${r.getLineRight(line)}, boxWidth=${r.size.width})",
                    r.getLineRight(line) <= r.size.width + 1f,
                )
            }
        }
    }

    @Test
    fun l1HeaderCapWarningAndChevronSitClearOfAddSongFabOn392dp() {
        val state = sampleState()
        compose.setContent {
            CompositionLocalProvider(LocalStillFrames provides true) {
                FretwiseTheme {
                    Box(Modifier.fillMaxSize().background(Palette.Background).padding(top = 32.dp)) {
                        AppShell(tab = Tab.Practice, onTab = {}, metronomePlaying = false, songsLeftToday = state.todaySongs.size - state.doneToday) {
                            RepertoireScreen(state, RepertoireActions())
                        }
                    }
                }
            }
        }

        assertNoTextTruncation(
            "Chords",
            "Diagrams & drills",
            "Metronome",
            "80 BPM · 4/4",
            "Chord changes",
            "1-minute drill",
            "Strumming",
            "Patterns & play-along",
            "1 over · aim for 3",
            maxLinesAllowed = 1,
        )

        val l1Header = compose.onNode(hasClickAction() and hasText("Just picked up")).getBoundsInRoot()
        val capWarning = compose.onNodeWithText("1 over · aim for 3", useUnmergedTree = true).getBoundsInRoot()
        val addSongText = compose.onNodeWithText("Add song", useUnmergedTree = true).fetchSemanticsNode()
        var fabNode = addSongText.parent
        while (fabNode != null && SemanticsActions.OnClick !in fabNode.config) {
            fabNode = fabNode.parent
        }
        assertTrue("expected clickable Add song FAB container", fabNode != null)
        val fabBoundsPx = fabNode!!.boundsInRoot
        val density = compose.density
        val fabTop = with(density) { fabBoundsPx.top.toDp() }
        val fabHeight = with(density) { (fabBoundsPx.bottom - fabBoundsPx.top).toDp() }
        assertTrue("expected full FAB container height (got $fabHeight)", fabHeight >= 50.dp)

        assertTrue(
            "L1 header (including chevron and cap warning, bottom=${l1Header.bottom}) must sit above Add song FAB (top=$fabTop)",
            l1Header.bottom <= fabTop,
        )
        assertTrue(
            "L1 capacity warning (bottom=${capWarning.bottom}) must sit cleanly above Add song FAB (top=$fabTop)",
            capWarning.bottom <= fabTop,
        )
    }

    @Test
    fun quickToolCardsStayUntruncatedAtLargeFontScale() {
        val state = sampleState()
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalStillFrames provides true,
                LocalDensity provides Density(density = base.density, fontScale = 1.3f),
            ) {
                FretwiseTheme {
                    Box(Modifier.fillMaxSize().background(Palette.Background).padding(top = 32.dp)) {
                        AppShell(tab = Tab.Practice, onTab = {}, metronomePlaying = false, songsLeftToday = state.todaySongs.size - state.doneToday) {
                            RepertoireScreen(state, RepertoireActions())
                        }
                    }
                }
            }
        }

        assertNoTextTruncation(
            "Chords",
            "Diagrams & drills",
            "Metronome",
            "80 BPM · 4/4",
            "Chord changes",
            "1-minute drill",
            "Strumming",
            "Patterns & play-along",
        )
    }
}
