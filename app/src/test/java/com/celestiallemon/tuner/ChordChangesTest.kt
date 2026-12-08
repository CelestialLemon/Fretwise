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
import com.celestiallemon.tuner.playalong.ChartLoop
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
import com.celestiallemon.tuner.practice.appendChord
import com.celestiallemon.tuner.practice.moveChordAt
import com.celestiallemon.tuner.practice.removeChordAt
import com.celestiallemon.tuner.ui.ChordChangesActions
import com.celestiallemon.tuner.ui.ChordChangesScreen
import com.celestiallemon.tuner.ui.FretwiseTheme
import com.celestiallemon.tuner.ui.SongChordInfo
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
        vm.move(2, -1)
        assertEquals(listOf("C", "D", "G", "Em"), vm.state.value.chords)
        vm.move(0, -1) // already first
        vm.move(3, 1) // already last
        assertEquals(listOf("C", "D", "G", "Em"), vm.state.value.chords)
        vm.move(0, 1)
        assertEquals(listOf("D", "C", "G", "Em"), vm.state.value.chords)
        assertEquals(listOf("D", "C", "G", "Em"), viewModel().state.value.chords)
    }

    @Test
    fun tappingAChordInTheLoopOffersMoveAndRemove() {
        val state = mutableStateOf(ChordChangesUiState(chords = listOf("C", "G", "D", "G"), bpm = 60))
        val moves = mutableListOf<Pair<Int, Int>>()
        compose.setContent {
            FretwiseTheme {
                ChordChangesScreen(
                    state = state.value,
                    playhead = { null },
                    actions = ChordChangesActions(
                        removeAt = { i -> state.value = state.value.copy(chords = removeChordAt(state.value.chords, i)) },
                        move = { i, d -> moves += i to d; state.value = state.value.copy(chords = moveChordAt(state.value.chords, i, d)) },
                    ),
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText("Tap a chord in your loop to move or remove it. Repeat a chord to hold it for another beat.").assertExists()
        compose.onNodeWithContentDescription("Move D later").assertDoesNotExist()
        // The loop row comes before the chord grid, so its "D" is the first one.
        compose.onAllNodesWithText("D").onFirst().performClick()
        compose.onNodeWithContentDescription("Move D later").performClick()
        assertEquals(listOf(2 to 1), moves)
        assertEquals(listOf("C", "G", "G", "D"), state.value.chords)
        // D is now last and still selected: it can't go later, but can go earlier.
        compose.onNodeWithContentDescription("Move D later").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Move D earlier").assertIsEnabled().performClick()
        assertEquals(listOf("C", "G", "D", "G"), state.value.chords)
        compose.onNodeWithContentDescription("Remove D").performClick()
        assertEquals(listOf("C", "G", "G"), state.value.chords)
        compose.onNodeWithContentDescription("Remove D").assertDoesNotExist()
    }

    @Test
    fun aLoopIsClearedAndBuiltAgainOneChordAtATime() {
        val state = mutableStateOf(ChordChangesUiState(chords = listOf("C", "G"), bpm = 60))
        compose.setContent {
            FretwiseTheme {
                ChordChangesScreen(
                    state = state.value,
                    playhead = { null },
                    actions = ChordChangesActions(
                        add = { c -> state.value = state.value.copy(chords = appendChord(state.value.chords, c), cleared = null) },
                        removeLast = { state.value = state.value.copy(chords = state.value.chords.dropLast(1)) },
                        clear = { state.value = state.value.copy(chords = emptyList(), cleared = state.value.chords) },
                        undoClear = { state.value = state.value.copy(chords = state.value.cleared!!, cleared = null) },
                    ),
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText("Clear").performClick()
        assertEquals(emptyList<String>(), state.value.chords)
        compose.onNodeWithText("Empty: add chords to build a loop").assertExists()
        compose.onNodeWithText("Start 1-minute drill").assertIsNotEnabled()
        // Undo is offered until the loop changes again.
        compose.onNodeWithText("Undo clear").performClick()
        assertEquals(listOf("C", "G"), state.value.chords)
        compose.onNodeWithText("Clear").performClick()

        // G then C: the order they're tapped in.
        compose.onNodeWithText("G").performScrollTo().performClick()
        compose.onNodeWithText("Add at least two different chords. A chord can go in more than once.").assertExists()
        compose.onAllNodesWithText("C").onFirst().performScrollTo().performClick()
        assertEquals(listOf("G", "C"), state.value.chords)
        compose.onNodeWithText("Undo clear").assertDoesNotExist()
        // The same chord again, for a G C G loop.
        compose.onAllNodesWithText("G")[1].performScrollTo().performClick()
        assertEquals(listOf("G", "C", "G"), state.value.chords)
        compose.onNodeWithText("×2").assertExists()
        compose.onNodeWithContentDescription("Remove the last chord").performClick()
        assertEquals(listOf("G", "C"), state.value.chords)
        compose.onNodeWithText("Start 1-minute drill").assertIsEnabled()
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
        vm.add("D")
        vm.add("G")
        vm.removeAt(0)
        vm.setBpm(72)
        assertEquals(listOf("G", "D", "G"), vm.state.value.chords)
        // A fresh view model (app restart) gets the same loop and tempo.
        val again = viewModel()
        assertEquals(listOf("G", "D", "G"), again.state.value.chords)
        assertEquals(72, again.state.value.bpm)
        // Nothing went into the metronome's preferences.
        assertTrue(app.getSharedPreferences("metronome", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun eachSongKeepsItsOwnLoopAndTempoBuiltFromItsChords() {
        val mine = listOf("C", "G", "D", "Em")
        val vm = viewModel()
        vm.add("A")
        vm.setBpm(72)
        // A song starts on its first loop, at the free tempo, and only takes its own chords.
        vm.open("mine", mine, defaultLoop = listOf("C", "G", "D", "Em", "D"))
        assertEquals("mine", vm.state.value.songId)
        assertEquals(mine, vm.state.value.palette)
        assertEquals(listOf("C", "G", "D", "Em", "D"), vm.state.value.chords)
        assertEquals(72, vm.state.value.bpm)
        vm.add("F")
        vm.setChords(listOf("Em", "A", "D"))
        assertEquals("A isn't in the song", listOf("Em", "D"), vm.state.value.chords)
        vm.setBpm(90)
        // Free practice still has its own loop and tempo.
        vm.open(null)
        assertEquals(listOf("C", "G", "A"), vm.state.value.chords)
        assertEquals(72, vm.state.value.bpm)
        assertEquals(emptyList<String>(), vm.state.value.palette)
        // Back on the song after an app restart, its loop and tempo are as left.
        val again = viewModel()
        again.open("mine", mine, defaultLoop = listOf("C", "G"))
        assertEquals(listOf("Em", "D"), again.state.value.chords)
        assertEquals(90, again.state.value.bpm)
        // A song practiced at the tempo it started with keeps it when free practice's tempo changes.
        again.open("perfect", listOf("G", "Em", "C", "D"))
        assertEquals(72, again.state.value.bpm)
        again.open(null)
        again.setBpm(120)
        again.open("perfect", listOf("G", "Em", "C", "D"))
        assertEquals(72, again.state.value.bpm)
        // A song without chords (typed in by hand) gets the whole library, but still its own loop.
        again.open("manual", emptyList())
        assertEquals(listOf("C", "G"), again.state.value.chords)
        again.add("A")
        assertEquals(listOf("C", "G", "A"), again.state.value.chords)
    }

    @Test
    fun aSongWhoseChordsChangedGetsItsNewLoopNotAnEmptyOne() {
        val vm = viewModel()
        vm.open("mine", listOf("C", "G", "D"), defaultLoop = listOf("C", "G"))
        vm.setChords(listOf("G", "D"))
        // The chart is transposed: none of the saved chords are in the song any more.
        val again = viewModel()
        again.open("mine", listOf("A", "E", "B"), defaultLoop = listOf("A", "E"))
        assertEquals(listOf("A", "E"), again.state.value.chords)
        // A loop the user cleared stays cleared.
        again.clear()
        assertEquals(emptyList<String>(), viewModel().also { it.open("mine", listOf("A", "E", "B"), listOf("A", "E")) }.state.value.chords)
    }

    @Test
    fun comingBackToAFinishedDrillStartsAtTheSetup() {
        val engine = CapturingEngine()
        val vm = make { ChordChangesViewModel(app, engine) }
        vm.open("mine", listOf("C", "G"))
        vm.start()
        engine.finishes.single()(PracticeSummary(60, 60, 60, 60, 60))
        assertEquals(60L, vm.state.value.result?.changes)
        vm.stop()
        vm.open("mine", listOf("C", "G"))
        assertNull(vm.state.value.result)
    }

    @Test
    fun aSelectionInTheLoopIsDroppedWhenTheLoopIsReplaced() {
        val state = mutableStateOf(ChordChangesUiState(chords = listOf("C", "G"), bpm = 60))
        compose.setContent {
            FretwiseTheme {
                ChordChangesScreen(
                    state = state.value,
                    playhead = { null },
                    actions = ChordChangesActions(
                        add = { c -> state.value = state.value.copy(chords = appendChord(state.value.chords, c)) },
                        clear = { state.value = state.value.copy(chords = emptyList(), cleared = state.value.chords) },
                    ),
                    onBack = {},
                )
            }
        }
        compose.onAllNodesWithText("G").onFirst().performClick()
        compose.onNodeWithContentDescription("Remove G").assertExists()
        compose.onNodeWithText("Clear").performClick()
        compose.waitForIdle()
        // Undoing the clear brings the loop back, but not the selection.
        state.value = state.value.copy(chords = listOf("C", "G"), cleared = null)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Remove G").assertDoesNotExist()
        state.value = state.value.copy(chords = emptyList())
        compose.waitForIdle()
        // Rebuilt to C, G: G is at the place selected before, but it's a new loop, so nothing is selected.
        compose.onAllNodesWithText("C").onFirst().performScrollTo().performClick()
        compose.onAllNodesWithText("G").onFirst().performScrollTo().performClick()
        assertEquals(listOf("C", "G"), state.value.chords)
        compose.onNodeWithContentDescription("Remove G").assertDoesNotExist()
    }

    @Test
    fun switchingSongsStopsTheDrill() {
        val vm = viewModel()
        vm.start()
        assertTrue(vm.state.value.running)
        vm.open(null)
        assertTrue("Opening the same scope again leaves the drill alone", vm.state.value.running)
        vm.open("mine", listOf("C", "G"))
        assertFalse(vm.state.value.running)
    }

    @Test
    fun aSongOffersItsLoopsAndChordsAndHandsOffToItsVideo() {
        val state = mutableStateOf(ChordChangesUiState(songId = "mine", palette = listOf("C", "G", "D", "Em"), chords = listOf("C", "G")))
        val picked = mutableListOf<List<String>>()
        var stopped = 0
        var played = 0
        compose.setContent {
            FretwiseTheme {
                ChordChangesScreen(
                    state = state.value,
                    playhead = { null },
                    actions = ChordChangesActions(
                        setChords = { picked += it; state.value = state.value.copy(chords = it) },
                        add = { state.value = state.value.copy(chords = state.value.chords + it) },
                        stop = { stopped++ },
                    ),
                    onBack = {},
                    song = SongChordInfo(
                        title = "Mine",
                        details = "No capo · Key of G",
                        loops = listOf(ChartLoop("Chorus", listOf("C", "G", "D", "Em", "D")), ChartLoop("", listOf("Em", "D"))),
                        canPlay = true,
                    ),
                    onPlaySong = { played++ },
                )
            }
        }
        compose.onNodeWithText("Mine").assertExists()
        compose.onNodeWithText("Chord changes · No capo · Key of G").assertExists()
        compose.onNodeWithText("FROM THE SONG").assertExists()
        compose.onNodeWithText("QUICK PICKS").assertDoesNotExist()
        compose.onNodeWithText("Chorus").performClick()
        assertEquals(listOf(listOf("C", "G", "D", "Em", "D")), picked)
        compose.onNodeWithText("Em ↔ D").performScrollTo().performClick()
        assertEquals(listOf("Em", "D"), state.value.chords)
        // The song's chords, with diagrams, rather than the whole library.
        compose.onNodeWithText("CHORDS IN THIS SONG · TAP TO ADD").performScrollTo()
        compose.onNodeWithContentDescription("Em chord diagram").assertExists()
        compose.onNodeWithText("Am").assertDoesNotExist()
        compose.onNodeWithContentDescription("D chord diagram").performScrollTo().performClick()
        assertEquals(listOf("Em", "D", "D"), state.value.chords)
        compose.onNodeWithText("Play song").performClick()
        assertEquals(1, stopped)
        assertEquals(1, played)
    }

    @Test
    fun aClearedLoopStaysEmptyUntilRebuiltAndWontStart() {
        val vm = viewModel()
        vm.clear()
        assertEquals(emptyList<String>(), vm.state.value.chords)
        assertEquals(listOf("C", "G"), vm.state.value.cleared)
        vm.undoClear()
        assertEquals(listOf("C", "G"), vm.state.value.chords)
        assertNull(vm.state.value.cleared)
        vm.clear()
        vm.add("Am")
        assertNull("Any edit ends the chance to undo the clear", vm.state.value.cleared)
        vm.start()
        assertFalse("One chord is not a loop", vm.state.value.running)
        vm.removeLast()
        // Restarting the app keeps the empty loop, rather than bringing back the default.
        assertEquals(emptyList<String>(), viewModel().state.value.chords)
        // Unknown saved chords are dropped, and the tempo is kept in range.
        app.getSharedPreferences(ChordChangesViewModel.PrefsName, Context.MODE_PRIVATE).edit()
            .putString("chords", "Xyz|G|G|C")
            .putInt("bpm", 9_999)
            .commit()
        val restored = viewModel()
        assertEquals(listOf("G", "G", "C"), restored.state.value.chords)
        assertEquals(250, restored.state.value.bpm)
    }

    @Test
    fun aHeldChordIsNotCountedAsAChange() {
        val engine = CapturingEngine()
        val vm = make { ChordChangesViewModel(app, engine) }
        vm.setChords(listOf("C", "C", "G", "G"))
        vm.start()
        engine.finishes.single()(PracticeSummary(60, 60, 60, 60, 60))
        assertEquals(30L, vm.state.value.result?.changes)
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
        val added = mutableListOf<String>()
        compose.setContent {
            FretwiseTheme {
                ChordChangesScreen(
                    state = state.value,
                    playhead = { null },
                    actions = ChordChangesActions(
                        add = { added += it; state.value = state.value.copy(chords = state.value.chords + it) },
                        start = { started++ },
                    ),
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText("Start 1-minute drill").assertIsNotEnabled()
        compose.onNodeWithText("Add at least two different chords. A chord can go in more than once.").assertExists()
        compose.onNodeWithText("Em").performScrollTo().performClick()
        assertEquals(listOf("Em"), added)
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
