package com.celestiallemon.tuner

import android.app.Application
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celestiallemon.tuner.metronome.MetronomeViewModel
import com.celestiallemon.tuner.practice.ChordChangesUiState
import com.celestiallemon.tuner.practice.ChordChangesViewModel
import com.celestiallemon.tuner.practice.ChordCountInBeats
import com.celestiallemon.tuner.practice.ChordDrillResult
import com.celestiallemon.tuner.practice.PracticeEngine
import com.celestiallemon.tuner.practice.PracticePlayhead
import com.celestiallemon.tuner.practice.PracticeSampleRate
import com.celestiallemon.tuner.practice.StepMark
import com.celestiallemon.tuner.ui.ChordChangesActions
import com.celestiallemon.tuner.ui.ChordChangesScreen
import com.celestiallemon.tuner.ui.FretwiseTheme
import com.celestiallemon.tuner.ui.LocalStillFrames
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [36], qualifiers = "w392dp-h850dp-xxhdpi")
class ChordChangesTest {
    @get:Rule val compose = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val stores = mutableListOf<ViewModelStore>()

    @Before
    fun clean() {
        app.getSharedPreferences(ChordChangesViewModel.PrefsName, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("metronome", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun clearViewModels() = stores.forEach { it.clear() }

    /** Makes a view model the way the app does, in a store whose clear() calls onCleared(). */
    private inline fun <reified T : ViewModel> make(crossinline create: () -> T): T {
        val store = ViewModelStore().also { stores += it }
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <V : ViewModel> create(modelClass: Class<V>): V = create() as V
        }
        return ViewModelProvider(store, factory)[T::class.java]
    }

    private fun viewModel(sinks: FakeSinks = FakeSinks()) = make { ChordChangesViewModel(app, PracticeEngine(PracticeSampleRate, sinks)) }

    @Test
    fun startsWithTwoChordsAndRemembersTheChoiceInItsOwnPreferences() {
        val vm = viewModel()
        assertEquals(listOf("C", "G"), vm.state.value.chords)
        assertEquals(60, vm.state.value.bpm)
        vm.toggle("D")
        vm.toggle("Em")
        vm.toggle("C")
        vm.setBpm(72)
        assertEquals(listOf("G", "D", "Em"), vm.state.value.chords)
        // A fresh view model (app restart) gets the same loop and tempo.
        val again = viewModel()
        assertEquals(listOf("G", "D", "Em"), again.state.value.chords)
        assertEquals(72, again.state.value.bpm)
        // Nothing went into the metronome's preferences.
        assertTrue(app.getSharedPreferences("metronome", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun neverDropsBelowTwoChordsAndIgnoresUnknownSavedOnes() {
        val vm = viewModel()
        vm.toggle("C")
        assertEquals(listOf("C", "G"), vm.state.value.chords)
        vm.setChords(listOf("C"))
        assertEquals(listOf("C", "G"), vm.state.value.chords)
        app.getSharedPreferences(ChordChangesViewModel.PrefsName, Context.MODE_PRIVATE).edit()
            .putString("chords", "Xyz|G")
            .putInt("bpm", 9_999)
            .commit()
        val fallback = viewModel()
        assertEquals(listOf("C", "G"), fallback.state.value.chords)
        assertEquals(250, fallback.state.value.bpm)
    }

    @Test
    fun aFullMinuteEndsWithASummaryAndTheStreamReleased() {
        val sinks = FakeSinks()
        val vm = viewModel(sinks)
        vm.setChords(listOf("Am", "E", "G"))
        vm.setBpm(180)
        vm.start()
        assertTrue(vm.state.value.running)
        assertEquals(listOf("Am", "E", "G"), vm.state.value.drillChords)
        assertTrue(waitUntil(20_000) { vm.state.value.result != null })
        val s = vm.state.value
        assertFalse(s.running)
        assertEquals(ChordDrillResult(180, 180, listOf("Am", "E", "G")), s.result)
        assertTrue(sinks.made.single().released)
        assertFalse(vm.engine.isRunning)
        vm.dismissResult()
        assertNull(vm.state.value.result)
    }

    @Test
    fun stopAndClearingTheViewModelSilenceTheDrill() {
        val sinks = FakeSinks { FakeSink(writeDelayMs = 5) }
        val vm = viewModel(sinks)
        vm.start()
        assertTrue(waitUntil { vm.playhead() != null })
        vm.stop()
        assertFalse(vm.state.value.running)
        assertTrue(sinks.made.last().released)
        assertNull(vm.state.value.result)

        vm.start()
        assertTrue(waitUntil { vm.playhead() != null })
        stores.forEach { it.clear() } // onCleared
        assertTrue(sinks.made.last().released)
        assertFalse(vm.engine.isRunning)
    }

    @Test
    fun tempoChangedDuringTheDrillReachesTheEngine() {
        val sinks = FakeSinks { FakeSink(writeDelayMs = 5) }
        val vm = viewModel(sinks)
        vm.setBpm(80)
        vm.start()
        assertEquals(80, vm.engine.bpm)
        vm.nudge(1)
        assertEquals(81, vm.state.value.bpm)
        assertEquals(81, vm.engine.bpm)
        vm.stop()
        // Not running: the tempo is only stored for the next drill.
        vm.setBpm(90)
        assertEquals(0, vm.engine.bpm)
        assertEquals(90, vm.state.value.bpm)
    }

    @Test
    fun theStandaloneDrillLeavesTheMetronomeAlone() {
        val metronome = make { MetronomeViewModel(app) }
        metronome.setBpm(95)
        val vm = viewModel(FakeSinks { FakeSink(writeDelayMs = 5) })
        vm.setBpm(120)
        vm.start()
        vm.nudge(-5)
        vm.stop()
        assertEquals(95, metronome.state.value.bpm)
        assertEquals(95, metronome.engine.bpm)
        assertFalse(metronome.state.value.playing)
        assertEquals(95, app.getSharedPreferences("metronome", Context.MODE_PRIVATE).getInt("bpm", -1))
        // No repertoire file was written either.
        assertFalse(File(app.filesDir, "repertoire.json").exists())
    }

    // ---- Screen ------------------------------------------------------------------------------------------------

    @Test
    fun pickerNeedsTwoChordsAndStartsTheDrill() {
        val state = mutableStateOf(ChordChangesUiState(chords = listOf("C"), bpm = 60))
        var started = 0
        val toggled = mutableListOf<String>()
        compose.setContent {
            FretwiseTheme {
                ChordChangesScreen(
                    state = state.value,
                    playhead = { null },
                    actions = ChordChangesActions(
                        toggle = { toggled += it; state.value = state.value.copy(chords = state.value.chords + it) },
                        start = { started++ },
                    ),
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText("Start 1-minute drill").assertIsNotEnabled()
        compose.onNodeWithText("Tap chords below to add them. You need at least two.").assertExists()
        compose.onNodeWithText("Em").performScrollTo().performClick()
        assertEquals(listOf("Em"), toggled)
        compose.onNodeWithText("Start 1-minute drill").assertIsEnabled().performClick()
        assertEquals(1, started)
        compose.onNodeWithText("4-beat count-in, then 60 changes in 60s").assertExists()
    }

    @Test
    fun stageShowsTheCountInThenTheChordToPlayAndTheNextOne() {
        val sr = PracticeSampleRate
        val head = mutableStateOf(0L)
        val playhead = {
            val h = head.value
            val step = h / sr // 60 BPM: one step a second
            PracticePlayhead(h, StepMark(step, step * sr, sr.toLong(), 60), if (h >= 4L * sr) 4L * sr else null, if (h >= 4L * sr) 64L * sr else null, sr)
        }
        val state = ChordChangesUiState(chords = listOf("C", "G", "D"), drillChords = listOf("C", "G", "D"), bpm = 60, running = true)
        var stops = 0
        compose.setContent {
            CompositionLocalProvider(LocalStillFrames provides true) {
                FretwiseTheme {
                    ChordChangesScreen(state, playhead, ChordChangesActions(stop = { stops++ }), onBack = {})
                }
            }
        }
        compose.onNodeWithContentDescription("Count-in beat 1").assertExists()
        compose.onNodeWithText("Start on C").assertExists()
        compose.onNodeWithContentDescription("Next chord C").assertExists()

        // 5.5 s: practice beat 1 (the second chord, G); D is next.
        compose.runOnIdle { head.value = (5.5 * sr).toLong() }
        compose.onNodeWithContentDescription("Play G").assertExists()
        compose.onNodeWithContentDescription("Next chord D").assertExists()
        compose.onNodeWithContentDescription("Time left 0:59").assertExists()

        compose.onNodeWithText("Stop").performClick()
        assertEquals(1, stops)
    }

    @Test
    fun summaryOffersAQuickRestart() {
        var started = 0
        val bpms = mutableListOf<Int>()
        compose.setContent {
            FretwiseTheme {
                ChordChangesScreen(
                    ChordChangesUiState(chords = listOf("C", "G"), bpm = 70, result = ChordDrillResult(70, 70, listOf("C", "G"))),
                    playhead = { null },
                    actions = ChordChangesActions(start = { started++ }, setBpm = { bpms += it }),
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText("chord changes in 1:00 at 70 BPM").assertExists()
        compose.onNodeWithText("Go again at 70 BPM").performClick()
        compose.onNodeWithText("+5 BPM & go").performClick()
        assertEquals(2, started)
        assertEquals(listOf(75), bpms)
    }

    @Test
    fun backStopsTheDrillFirst() {
        val calls = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalStillFrames provides true) {
                FretwiseTheme {
                    ChordChangesScreen(
                        ChordChangesUiState(running = true, drillChords = listOf("C", "G")),
                        playhead = { null },
                        actions = ChordChangesActions(stop = { calls += "stop" }),
                        onBack = { calls += "back" },
                    )
                }
            }
        }
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(listOf("stop", "back"), calls)
        assertNotNull(ChordCountInBeats)
    }
}
