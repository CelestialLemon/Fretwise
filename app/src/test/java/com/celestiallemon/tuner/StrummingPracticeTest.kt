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
import com.celestiallemon.tuner.playalong.StrumDir
import com.celestiallemon.tuner.practice.GuideStrumGain
import com.celestiallemon.tuner.practice.PracticeEngine
import com.celestiallemon.tuner.practice.PracticePlayhead
import com.celestiallemon.tuner.practice.PracticeSampleRate
import com.celestiallemon.tuner.practice.StarterPatterns
import com.celestiallemon.tuner.practice.StepMark
import com.celestiallemon.tuner.practice.StrumGrid
import com.celestiallemon.tuner.practice.StrumPatternStore
import com.celestiallemon.tuner.practice.StrumPlayMode
import com.celestiallemon.tuner.practice.StrummingUiState
import com.celestiallemon.tuner.practice.StrummingViewModel
import com.celestiallemon.tuner.practice.Subdivision
import com.celestiallemon.tuner.practice.newStrumGrid
import com.celestiallemon.tuner.practice.parseStrokes
import com.celestiallemon.tuner.ui.FretwiseTheme
import com.celestiallemon.tuner.ui.LocalStillFrames
import com.celestiallemon.tuner.ui.StrummingActions
import com.celestiallemon.tuner.ui.StrummingScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLooper
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [36], qualifiers = "w392dp-h850dp-xxhdpi")
class StrummingPracticeTest {
    @get:Rule val compose = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val file get() = File(app.filesDir, StrumPatternStore.FileName)
    private val stores = mutableListOf<ViewModelStore>()

    @Before
    fun clean() {
        app.filesDir.listFiles()?.forEach { it.deleteRecursively() }
        app.getSharedPreferences(StrummingViewModel.PrefsName, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun clearViewModels() = stores.forEach { it.clear() }

    private fun viewModel(sinks: FakeSinks = FakeSinks { FakeSink(writeDelayMs = 5) }): StrummingViewModel {
        val store = ViewModelStore().also { stores += it }
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <V : ViewModel> create(modelClass: Class<V>): V =
                StrummingViewModel(app, PracticeEngine(PracticeSampleRate, sinks), io = Dispatchers.Unconfined) as V
        }
        val vm = ViewModelProvider(store, factory)[StrummingViewModel::class.java]
        idle()
        return vm
    }

    private fun idle() = ShadowLooper.idleMainLooper()

    private fun StrummingViewModel.flush() {
        idle()
        runBlocking { awaitSaves() }
        idle()
    }

    private fun grid(id: String, name: String, code: String, beats: Int = 4, sub: Subdivision = Subdivision.Eighth, at: Long = 1L) =
        StrumGrid(id, name, beats, sub, parseStrokes(code)!!, at)

    // ---- Store ------------------------------------------------------------------------------------------------

    @Test
    fun storeSavesReopensUpdatesAndDeletes() {
        val store = StrumPatternStore(file)
        assertEquals(emptyList<StrumGrid>(), store.load().patterns)
        val a = grid("a", "Campfire", "D-DU-UDU")
        val b = grid("b", "Funk", "D-DU-UDU--DU-UDU", sub = Subdivision.Sixteenth, at = 2)
        store.save(listOf(a, b))
        assertEquals(listOf(a, b), StrumPatternStore(file).load().patterns)
        val a2 = a.copy(name = "Campfire 2", strokes = parseStrokes("DUDUDUDU")!!, updatedAt = 3)
        store.save(listOf(a2, b))
        assertEquals(listOf(a2, b), StrumPatternStore(file).load().patterns)
        store.save(listOf(b))
        assertEquals(listOf(b), StrumPatternStore(file).load().patterns)
        // Starters and unsaved patterns are never written.
        store.save(listOf(b, StarterPatterns.first(), newStrumGrid()))
        assertEquals(listOf(b), StrumPatternStore(file).load().patterns)
        assertFalse(File(file.parentFile, file.name + ".tmp").exists())
    }

    @Test
    fun unreadableFileIsKeptAsideAndNeverOverwritten() {
        file.writeText("{ this is not json")
        val store = StrumPatternStore(file)
        val loaded = store.load()
        assertTrue(loaded.patterns.isEmpty())
        val kept = File(app.filesDir, loaded.keptUnreadableAs!!)
        assertEquals("{ this is not json", kept.readText())
        // Saving now starts a fresh file and leaves the kept one alone.
        store.save(listOf(grid("a", "A", "D-D-D-D-")))
        assertEquals(1, StrumPatternStore(file).load().patterns.size)
        assertEquals("{ this is not json", kept.readText())
        // A file of the wrong shape counts as unreadable too.
        file.writeText("""{"version":1,"patterns":"nope"}""")
        assertNotNull(StrumPatternStore(file).load().keptUnreadableAs)
    }

    @Test
    fun brokenPatternsAreSkippedAndTheRestKept() {
        file.writeText(
            """
            {"version":1,"futureField":true,"patterns":[
              {"id":"ok","name":"Good","beats":4,"subdivision":"Eighth","strokes":"D-DU-UDU","updatedAt":5,"color":"red"},
              {"id":"short","name":"Too short","beats":4,"subdivision":"Eighth","strokes":"D-D"},
              {"id":"bad","name":"Bad stroke","beats":2,"subdivision":"Eighth","strokes":"DZDU"},
              {"id":"sub","name":"Unknown grid","beats":2,"subdivision":"Triplet","strokes":"DUD"},
              {"id":"starter:folk","name":"Fake starter","beats":4,"subdivision":"Eighth","strokes":"D-DU-UDU"},
              {"name":"No id"},
              42,
              {"id":"ok","name":"Duplicate","beats":4,"subdivision":"Eighth","strokes":"DDDDDDDD"}
            ]}
            """.trimIndent(),
        )
        val loaded = StrumPatternStore(file).load()
        assertEquals(listOf("ok"), loaded.patterns.map { it.id })
        assertEquals("Good", loaded.patterns.single().name)
        assertEquals(6, loaded.skipped)
        assertNull(loaded.keptUnreadableAs)
    }

    @Test
    fun aFileFromANewerVersionIsBackedUpBeforeBeingRewritten() {
        val text = """{"version":7,"patterns":[{"id":"ok","name":"Good","beats":4,"subdivision":"Eighth","strokes":"D-DU-UDU"}]}"""
        file.writeText(text)
        val loaded = StrumPatternStore(file).load()
        assertEquals(1, loaded.patterns.size)
        assertEquals(text, File(app.filesDir, "strum_patterns.v7.bak.json").readText())
    }

    @Test
    fun patternsLiveInTheirOwnFileAndLeaveOtherSavesAlone() {
        val repertoire = File(app.filesDir, "repertoire.json").apply { writeText("""{"songs":[]}""") }
        val metronome = app.getSharedPreferences("metronome", Context.MODE_PRIVATE)
        metronome.edit().putInt("bpm", 101).commit()
        val vm = viewModel()
        vm.save()
        vm.setBpm(132)
        vm.flush()
        assertTrue(file.exists())
        assertEquals("""{"songs":[]}""", repertoire.readText())
        assertEquals(101, metronome.getInt("bpm", -1))
        assertEquals(setOf("repertoire.json", StrumPatternStore.FileName), app.filesDir.list()!!.toSet())
    }

    // ---- View model: editing and saving -----------------------------------------------------------------------

    @Test
    fun saveWithoutTypingGetsANameAndReopensAfterRestart() {
        val vm = viewModel()
        assertTrue(vm.state.value.loaded)
        assertTrue(vm.state.value.canSave)
        vm.cycle(1) // add an up on "1 &"
        vm.save()
        vm.flush()
        val saved = vm.state.value.saved.single()
        assertEquals("Pattern 1", saved.name)
        assertEquals("DUDU-UDU", saved.strokeCode())
        assertFalse(vm.state.value.unsaved)
        assertFalse(vm.state.value.canSave)

        // Restart: the pattern is there and open again.
        val again = viewModel()
        assertEquals(listOf(saved), again.state.value.saved)
        assertEquals(saved, again.state.value.editor)
        assertEquals(saved.id, again.state.value.editingSaved?.id)
    }

    @Test
    fun updateRenameCopyDeleteAndUndo() {
        val vm = viewModel()
        vm.save("Campfire")
        vm.flush()
        val id = vm.state.value.saved.single().id
        // Update in place.
        vm.setSubdivision(Subdivision.Sixteenth)
        assertTrue(vm.state.value.unsaved)
        vm.save()
        vm.flush()
        assertEquals(1, vm.state.value.saved.size)
        assertEquals(id, vm.state.value.saved.single().id)
        assertEquals(Subdivision.Sixteenth, vm.state.value.saved.single().subdivision)
        // Rename saves straight away.
        vm.rename("  Campfire 16ths  ")
        vm.flush()
        assertEquals("Campfire 16ths", StrumPatternStore(file).load().patterns.single().name)
        // Save a copy.
        vm.save(asNew = true)
        vm.flush()
        assertEquals(2, vm.state.value.saved.size)
        assertNotEquals(id, vm.state.value.editor.id)
        // Delete the copy, then undo.
        val copy = vm.state.value.editingSaved!!
        vm.delete(copy)
        vm.flush()
        assertEquals(listOf(id), StrumPatternStore(file).load().patterns.map { it.id })
        assertNull(vm.state.value.editingSaved)
        assertEquals(copy.strokes, vm.state.value.editor.strokes)
        vm.undoDelete()
        vm.flush()
        assertEquals(2, StrumPatternStore(file).load().patterns.size)
    }

    @Test
    fun startersAreReadOnlyAndSavingOneMakesACopy() {
        val vm = viewModel()
        val funk = StarterPatterns.last()
        vm.open(funk)
        assertTrue(vm.state.value.unsaved)
        vm.save()
        vm.flush()
        val saved = vm.state.value.saved.single()
        assertFalse(saved.isStarter)
        assertEquals("Pattern 1", saved.name)
        assertEquals(funk.strokes, saved.strokes)
        // A silent pattern can't be saved.
        vm.clear()
        assertFalse(vm.state.value.canSave)
        vm.save()
        vm.flush()
        assertEquals(1, vm.state.value.saved.size)
    }

    @Test
    fun corruptSaveIsReportedAndTheAppStillWorks() {
        file.writeText("garbage")
        val vm = viewModel()
        assertTrue(vm.state.value.loaded)
        assertTrue(vm.state.value.saved.isEmpty())
        vm.save("Fresh")
        vm.flush()
        assertEquals("Fresh", StrumPatternStore(file).load().patterns.single().name)
        assertTrue(app.filesDir.list()!!.any { it.startsWith("strum-patterns-unreadable-") })
    }

    // ---- View model: playing ----------------------------------------------------------------------------------

    @Test
    fun listenAndPracticeUseTheChosenTempoAndStopCleanly() {
        val sinks = FakeSinks { FakeSink(writeDelayMs = 5) }
        val vm = viewModel(sinks)
        vm.setBpm(72)
        vm.listen()
        assertEquals(StrumPlayMode.Listen, vm.state.value.mode)
        assertEquals(0, vm.state.value.playingCountIn)
        assertEquals(72, vm.engine.bpm)
        assertTrue(waitUntil { vm.playhead() != null })

        vm.practice()
        assertTrue(sinks.made[0].released)
        assertEquals(StrumPlayMode.Practice, vm.state.value.mode)
        assertEquals(8, vm.state.value.playingCountIn) // one bar of 8ths
        vm.setBpm(90)
        assertEquals(90, vm.engine.bpm)
        vm.stop()
        assertEquals(StrumPlayMode.Stopped, vm.state.value.mode)
        assertTrue(sinks.made.all { it.released })
        assertFalse(vm.engine.isRunning)

        vm.listen()
        assertTrue(waitUntil { vm.playhead() != null })
        stores.forEach { it.clear() } // onCleared
        assertTrue(sinks.made.last().released)
        assertFalse(vm.engine.isRunning)
    }

    @Test
    fun editsWhilePlayingKeepTheLoopUnlessTheBarChangesShape() {
        val sinks = FakeSinks { FakeSink(writeDelayMs = 5) }
        val vm = viewModel(sinks)
        vm.listen()
        assertTrue(waitUntil { sinks.made.size == 1 })
        vm.cycle(1)
        // Same shape: no restart.
        Thread.sleep(50)
        assertEquals(1, sinks.made.size)
        assertEquals(StrumDir.Up, vm.state.value.editor.strokes[1])
        vm.setSubdivision(Subdivision.Sixteenth)
        // New shape: the loop restarts in the same mode.
        assertTrue(waitUntil { sinks.made.size == 2 })
        assertTrue(sinks.made[0].released)
        assertEquals(StrumPlayMode.Listen, vm.state.value.mode)
        vm.stop()
    }

    @Test
    fun clickAndGuideSwitchesAreRemembered() {
        val vm = viewModel()
        vm.setClick(false)
        vm.setGuide(false)
        val again = viewModel()
        assertFalse(again.state.value.click)
        assertFalse(again.state.value.guide)
        assertEquals(0.55f, GuideStrumGain)
    }

    // ---- Screen -----------------------------------------------------------------------------------------------

    @Test
    fun editorTilesCycleAndSaveIsOneTap() {
        val state = mutableStateOf(StrummingUiState(loaded = true))
        val taps = mutableListOf<Int>()
        var saves = 0
        compose.setContent {
            FretwiseTheme {
                StrummingScreen(
                    state = state.value,
                    playhead = { null },
                    actions = StrummingActions(cycle = { taps += it }, save = { name, asNew -> if (name == null && !asNew) saves++ }),
                    onBack = {},
                )
            }
        }
        compose.onNodeWithContentDescription("Slot 1, 1: down").assertExists()
        compose.onNodeWithContentDescription("Slot 2, &: rest").performClick()
        compose.onNodeWithContentDescription("Slot 8, &: up").performClick()
        assertEquals(listOf(1, 7), taps)
        compose.onNodeWithText("Save pattern").performScrollTo().assertIsEnabled().performClick()
        assertEquals(1, saves)
        compose.onNodeWithText("Listen").assertExists()
        compose.onNodeWithText("Play along").assertExists()
        // A silent pattern can't be saved.
        compose.runOnIdle { state.value = state.value.copy(editor = newStrumGrid().copy(strokes = List(8) { StrumDir.Rest })) }
        compose.onNodeWithText("Save pattern").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun playheadHighlightsTheSoundingSlotAndShowsTheCountIn() {
        val sr = PracticeSampleRate
        val step = mutableStateOf(2L)
        val playhead = { PracticePlayhead(step.value * 24_000L, StepMark(step.value, step.value * 24_000L, 24_000L, 60), 8L * 24_000L, null, sr) }
        var stops = 0
        compose.setContent {
            CompositionLocalProvider(LocalStillFrames provides true) {
                FretwiseTheme {
                    StrummingScreen(
                        state = StrummingUiState(loaded = true, mode = StrumPlayMode.Practice, playingCountIn = 8, bpm = 60),
                        playhead = playhead,
                        actions = StrummingActions(stop = { stops++ }),
                        onBack = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Count-in 2 of 4").assertExists()
        compose.runOnIdle { step.value = 8L + 8L + 3L } // bar 2, slot 4 ("2 &")
        compose.onNodeWithText("Play along · bar 2").assertExists()
        compose.onNodeWithText("BPM · playing 60").assertExists()
        compose.onNodeWithText("Stop").performClick()
        assertEquals(1, stops)
    }
}
