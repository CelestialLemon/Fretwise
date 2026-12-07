package com.celestiallemon.tuner

import android.app.Application
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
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
import com.celestiallemon.tuner.practice.PracticeSummary
import com.celestiallemon.tuner.practice.StepMark
import com.celestiallemon.tuner.practice.StepScript
import com.celestiallemon.tuner.practice.moveChord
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

    /** Records each start's callbacks and plays nothing, so a test can fire them whenever it likes. */
    private class CapturingEngine : PracticeEngine(PracticeSampleRate, FakeSinks()) {
        val finishes = mutableListOf<(PracticeSummary) -> Unit>()
        val failures = mutableListOf<() -> Unit>()
        private var id = 0L
        override fun start(script: StepScript, bpm: Int, onFinished: (PracticeSummary) -> Unit, onFailure: () -> Unit): Long {
            finishes += onFinished
            failures += onFailure
            return ++id
        }
        override fun stop() {}
        override fun playhead(): PracticePlayhead? = null
    }

    // ---- Review regressions ----------------------------------------------------------------------------------

    @Test
    fun aStoppedOrReplacedDrillCanNeverReportIntoTheNewOne() {
        val engine = CapturingEngine()
        val vm = make { ChordChangesViewModel(app, engine) }
        vm.start()
        vm.stop()
        vm.start()
        assertEquals(2, engine.finishes.size)
        // The first drill's late "finished" and "failed" are ignored: the second is still running.
        engine.finishes[0](PracticeSummary(12, 60, 60, 60, 60))
        engine.failures[0]()
        assertTrue(vm.state.value.running)
        assertNull(vm.state.value.result)
        assertFalse(vm.state.value.failed)
        // The current one reports normally.
        engine.finishes[1](PracticeSummary(60, 60, 60, 60, 60))
        assertFalse(vm.state.value.running)
        assertEquals(60L, vm.state.value.result?.changes)
        // Once finished, a duplicate report changes nothing.
        engine.failures[1]()
        assertFalse(vm.state.value.failed)
    }

    @Test
    fun aMixedTempoMinuteIsLabelledAsSuch() {
        val engine = CapturingEngine()
        val vm = make { ChordChangesViewModel(app, engine) }
        vm.setBpm(60)
        vm.start()
        engine.finishes.single()(PracticeSummary(66, 60, 58, 72, 70))
        val r = vm.state.value.result!!
        assertEquals(ChordDrillResult(66, 70, listOf("C", "G"), minBpm = 58, maxBpm = 72), r)
        assertFalse(r.steadyTempo)
        assertEquals("at 58–72 BPM, ending at 70", r.tempoLabel)
        assertEquals("at 60 BPM", ChordDrillResult(60, 60, listOf("C", "G")).tempoLabel)
    }

    @Test
    fun theLoopCanBeReorderedAndTheOrderIsKept() {
        val vm = viewModel()
        vm.setChords(listOf("C", "G", "D", "Em"))
        vm.move("D", -1)
        assertEquals(listOf("C", "D", "G", "Em"), vm.state.value.chords)
        vm.move("C", -1) // already first
        vm.move("Em", 1) // already last
        assertEquals(listOf("C", "D", "G", "Em"), vm.state.value.chords)
        vm.move("C", 1)
        assertEquals(listOf("D", "C", "G", "Em"), vm.state.value.chords)
        assertEquals(listOf("D", "C", "G", "Em"), viewModel().state.value.chords)
    }

    @Test
    fun tappingAChordInTheLoopOffersMoveAndRemove() {
        val state = mutableStateOf(ChordChangesUiState(chords = listOf("C", "G", "D"), bpm = 60))
        val moves = mutableListOf<Pair<String, Int>>()
        compose.setContent {
            FretwiseTheme {
                ChordChangesScreen(
                    state = state.value,
                    playhead = { null },
                    actions = ChordChangesActions(
                        toggle = { c -> state.value = state.value.copy(chords = state.value.chords - c) },
                        move = { c, d -> moves += c to d; state.value = state.value.copy(chords = moveChord(state.value.chords, c, d)) },
                    ),
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText("Tap a chord in your loop to move it or take it out; tap chords below to add them.").assertExists()
        compose.onNodeWithContentDescription("Move G later").assertDoesNotExist()
        // The loop row comes before the chord grid, so its "G" is the first one.
        compose.onAllNodesWithText("G").onFirst().performClick()
        compose.onNodeWithContentDescription("Move G later").performClick()
        assertEquals(listOf("G" to 1), moves)
        assertEquals(listOf("C", "D", "G"), state.value.chords)
        // G is now last: it can't go later, but can go earlier.
        compose.onNodeWithContentDescription("Move G later").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Move G earlier").assertIsEnabled().performClick()
        assertEquals(listOf("C", "G", "D"), state.value.chords)
        compose.onNodeWithContentDescription("Remove G").performClick()
        assertEquals(listOf("C", "D"), state.value.chords)
        compose.onNodeWithContentDescription("Remove G").assertDoesNotExist()
    }

    @Test
    fun theLastBeatSaysFinishInsteadOfANextChord() {
        val sr = PracticeSampleRate
        val head = mutableStateOf((62.5 * sr).toLong())
        val playhead = {
            val step = head.value / sr
            PracticePlayhead(head.value, StepMark(step, step * sr, sr.toLong(), 60), 4L * sr, 64L * sr, sr)
        }
        val state = ChordChangesUiState(chords = listOf("C", "G"), drillChords = listOf("C", "G"), bpm = 60, running = true)
        compose.setContent {
            CompositionLocalProvider(LocalStillFrames provides true) {
                FretwiseTheme { ChordChangesScreen(state, playhead, ChordChangesActions(), onBack = {}) }
            }
        }
        // 62.5 s: practice beat 58 (C), with one more beat (G) to go after this one.
        compose.onNodeWithContentDescription("Last beat, then finish").assertDoesNotExist()
        compose.onNodeWithContentDescription("Next chord G").assertExists()
        // 63.5 s: the final beat.
        compose.runOnIdle { head.value = (63.5 * sr).toLong() }
        compose.onNodeWithContentDescription("Last beat, then finish").assertExists()
        compose.onNodeWithText("Finish").assertExists()
        compose.onAllNodesWithContentDescription("Next chord", substring = true).assertCountEquals(0)
    }

    @Test
    fun aMixedTempoSummarySaysSo() {
        compose.setContent {
            FretwiseTheme {
                ChordChangesScreen(
                    ChordChangesUiState(chords = listOf("C", "G"), bpm = 70, result = ChordDrillResult(66, 70, listOf("C", "G"), 58, 72)),
                    playhead = { null },
                    actions = ChordChangesActions(),
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText("chord changes in 1:00 at 58–72 BPM, ending at 70").assertExists()
        compose.onNodeWithText("The tempo changed during the minute.").assertExists()
    }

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
