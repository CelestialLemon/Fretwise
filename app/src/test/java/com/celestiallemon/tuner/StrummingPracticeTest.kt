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
import com.celestiallemon.tuner.practice.StepScript
import com.celestiallemon.tuner.practice.StrumGrid
import com.celestiallemon.tuner.practice.StrumPatternStore
import com.celestiallemon.tuner.practice.StrumPlayMode
import com.celestiallemon.tuner.practice.StrummingUiState
import com.celestiallemon.tuner.practice.StrummingViewModel
import com.celestiallemon.tuner.practice.Subdivision
import com.celestiallemon.tuner.practice.code
import com.celestiallemon.tuner.practice.newStrumGrid
import com.celestiallemon.tuner.practice.parseStrokes
import com.celestiallemon.tuner.ui.FretwiseTheme
import com.celestiallemon.tuner.ui.LocalStillFrames
import com.celestiallemon.tuner.ui.StrummingActions
import com.celestiallemon.tuner.ui.StrummingScreen
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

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

    private val inboxes = HashMap<StrummingViewModel, MutableList<StrummingViewModel.Message>>()
    private val collectors = mutableListOf<Job>()

    @After
    fun clearViewModels() {
        collectors.forEach { it.cancel() }
        stores.forEach { it.clear() }
    }

    private fun viewModel(
        sinks: FakeSinks = FakeSinks { FakeSink(writeDelayMs = 5) },
        io: CoroutineDispatcher = Dispatchers.Unconfined,
        engine: PracticeEngine = PracticeEngine(PracticeSampleRate, sinks),
    ): StrummingViewModel {
        val store = ViewModelStore().also { stores += it }
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <V : ViewModel> create(modelClass: Class<V>): V =
                StrummingViewModel(app, engine, io = io) as V
        }
        val vm = ViewModelProvider(store, factory)[StrummingViewModel::class.java]
        // Collect every message (snackbar) the view model sends, as it is sent.
        val inbox = mutableListOf<StrummingViewModel.Message>()
        inboxes[vm] = inbox
        collectors += CoroutineScope(Dispatchers.Unconfined).launch { vm.messages.collect { synchronized(inbox) { inbox += it } } }
        idle()
        return vm
    }

    private val StrummingViewModel.inbox: List<StrummingViewModel.Message>
        get() = inboxes.getValue(this).let { synchronized(it) { it.toList() } }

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
        val deleted = vm.inbox.last()
        assertEquals("Deleted ${copy.name}", deleted.text)
        deleted.undo!!()
        vm.flush()
        assertEquals(2, StrumPatternStore(file).load().patterns.size)
        // The editor still held the deleted pattern, so it is that saved pattern again.
        assertEquals(copy.id, vm.state.value.editingSaved?.id)
    }

    // ---- Review regressions: saving safely ---------------------------------------------------------------------

    @Test
    fun saveTappedWhileTheLibraryIsLoadingWaitsAndKeepsEveryPattern() {
        val existing = grid("old", "Campfire", "D-D-D-D-", at = 5)
        StrumPatternStore(file).save(listOf(existing))
        // A slow disk: the load can't run until the gate opens.
        val gate = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        executor.execute { gate.await() }
        try {
            val vm = viewModel(io = executor.asCoroutineDispatcher())
            assertFalse(vm.state.value.loaded)
            assertFalse("no saving before the library is read", vm.state.value.canSave)
            vm.cycle(1)
            vm.save("Mine")
            idle()
            assertTrue(vm.state.value.saved.isEmpty())
            gate.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 2 })
            vm.flush()
            val onDisk = StrumPatternStore(file).load().patterns
            assertEquals(setOf("Campfire", "Mine"), onDisk.map { it.name }.toSet())
            assertEquals(existing, onDisk.single { it.id == "old" })
            assertEquals("Mine", vm.state.value.editingSaved?.name)
            assertTrue(vm.inbox.any { it.text == "Saved as Mine" })
        } finally {
            gate.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun aFailedWriteLeavesTheEditorUnsavedAndRetryable() {
        val vm = viewModel()
        vm.cycle(1)
        // The temp file can't be created: every write fails.
        val blocker = File(app.filesDir, StrumPatternStore.FileName + ".tmp").apply { mkdirs() }
        File(blocker, "x").writeText("x")
        vm.save("Mine")
        vm.flush()
        val s = vm.state.value
        assertTrue(s.saved.isEmpty())
        assertNull(s.editingSaved)
        assertTrue("still unsaved", s.unsaved)
        assertTrue("Save is still offered", s.canSave)
        assertNull(s.editor.id)
        assertNull(app.getSharedPreferences(StrummingViewModel.PrefsName, Context.MODE_PRIVATE).getString("open", null))
        assertTrue(vm.inbox.last().text.startsWith("Couldn't save"))
        assertFalse(file.exists())
        // Fix the disk and try again: it saves.
        blocker.deleteRecursively()
        vm.save("Mine")
        vm.flush()
        assertEquals("Mine", vm.state.value.editingSaved?.name)
        assertFalse(vm.state.value.canSave)
        assertEquals(listOf("Mine"), StrumPatternStore(file).load().patterns.map { it.name })
    }

    @Test
    fun aFailedDeleteKeepsThePattern() {
        val vm = viewModel()
        vm.save("Keep")
        vm.flush()
        val kept = vm.state.value.saved.single()
        val blocker = File(app.filesDir, StrumPatternStore.FileName + ".tmp").apply { mkdirs() }
        File(blocker, "x").writeText("x")
        vm.delete(kept)
        vm.flush()
        assertEquals(listOf(kept), vm.state.value.saved)
        assertEquals(kept.id, vm.state.value.editingSaved?.id)
        assertTrue(vm.inbox.last().text.startsWith("Couldn't delete"))
        assertNull(vm.inbox.last().undo)
    }

    @Test
    fun aNewerFileThatCantBeBackedUpIsNeverOverwritten() {
        val text = """{"version":7,"patterns":[{"id":"ok","name":"Good","beats":4,"subdivision":"Eighth","strokes":"D-DU-UDU"}]}"""
        file.writeText(text)
        // Something already sits where the backup would go, and can't be replaced.
        File(app.filesDir, "strum_patterns.v7.bak.json").apply { mkdirs() }.resolve("x").writeText("x")
        val store = StrumPatternStore(file)
        val loaded = store.load()
        assertTrue(loaded.saveBlocked)
        assertTrue(loaded.backupFailed)
        assertEquals(1, loaded.patterns.size)
        assertTrue(runCatching { store.save(emptyList()) }.isFailure)
        assertEquals(text, file.readText())

        val vm = viewModel()
        assertTrue(vm.state.value.saveBlocked)
        assertFalse(vm.state.value.canSave)
        vm.save("Over it")
        vm.flush()
        assertEquals(text, file.readText())
        assertTrue(vm.inbox.any { it.text.contains("newer Fretwise") })
    }

    // ---- Review regressions: drafts and Undo --------------------------------------------------------------------

    @Test
    fun replacingAnUnsavedDraftCanBeUndone() {
        val vm = viewModel()
        assertFalse(vm.state.value.dirty)
        // Opening something over an untouched editor says nothing.
        vm.open(StarterPatterns[1])
        assertTrue(vm.inbox.isEmpty())
        vm.newPattern()
        vm.cycle(1)
        vm.rename("Draft")
        val draft = vm.state.value.editor
        assertTrue(vm.state.value.dirty)
        vm.open(StarterPatterns[2])
        assertEquals(StarterPatterns[2], vm.state.value.editor)
        val note = vm.inbox.last()
        assertEquals("Discarded unsaved changes to Draft", note.text)
        note.undo!!()
        assertEquals(draft, vm.state.value.editor)
        assertNull(vm.state.value.source)

        // New over an edited saved pattern: Undo brings back the edits, still linked to the saved pattern.
        vm.save()
        vm.flush()
        val saved = vm.state.value.editingSaved!!
        vm.cycle(3)
        val edited = vm.state.value.editor
        vm.newPattern()
        assertEquals(newStrumGrid(), vm.state.value.editor)
        vm.inbox.last().undo!!()
        assertEquals(edited, vm.state.value.editor)
        assertEquals(saved.id, vm.state.value.editingSaved?.id)
        assertTrue(vm.state.value.unsaved)
    }

    @Test
    fun eachDeleteUndoRestoresTheExactPatternItAnnounced() {
        val vm = viewModel()
        vm.save("A")
        vm.flush()
        vm.newPattern()
        vm.alternate()
        vm.save("B")
        vm.flush()
        val (b, a) = vm.state.value.saved
        assertEquals(listOf("B", "A"), listOf(b.name, a.name))
        // Two deletes in a row, each with its own snackbar.
        vm.delete(a)
        vm.delete(b)
        vm.flush()
        assertTrue(vm.state.value.saved.isEmpty())
        val undoA = vm.inbox.single { it.text == "Deleted A" }
        val undoB = vm.inbox.single { it.text == "Deleted B" }
        // The first snackbar's Undo brings back A, not the most recent delete.
        undoA.undo!!()
        vm.flush()
        assertEquals(listOf(a.id), vm.state.value.saved.map { it.id })
        assertEquals(listOf(a), StrumPatternStore(file).load().patterns)
        undoB.undo!!()
        vm.flush()
        assertEquals(setOf(a.id, b.id), vm.state.value.saved.map { it.id }.toSet())
        // Undoing twice does nothing more.
        undoA.undo()
        vm.flush()
        assertEquals(2, vm.state.value.saved.size)
    }

    @Test
    fun saveTappedWhileWriteIsInFlightSavesSnapshottedPatternEvenAfterOpeningAnother() {
        val executor = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        try {
            val vm = viewModel(io = executor.asCoroutineDispatcher())
            assertTrue(waitUntil { idle(); vm.state.value.loaded })
            vm.clear()
            vm.cycle(0); vm.cycle(2); vm.cycle(4); vm.cycle(6) // D-D-D-D-
            vm.save("A")
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 1 })
            vm.newPattern()
            vm.alternate() // DUDUDUDU
            vm.save("B")
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 2 })
            vm.newPattern()
            vm.save("C")
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 3 })
            vm.flush()

            val a = vm.state.value.saved.single { it.name == "A" }
            val b = vm.state.value.saved.single { it.name == "B" }
            val c = vm.state.value.saved.single { it.name == "C" }
            assertEquals("D-D-D-D-", a.strokeCode())
            assertEquals("DUDUDUDU", b.strokeCode())

            // Open A and edit it to DUD-D-D-.
            vm.open(a)
            vm.cycle(1)
            assertEquals("DUD-D-D-", vm.state.value.editor.strokeCode())

            // Block disk IO and kick off an in-flight write holding libraryLock.
            executor.execute { gate.await() }
            vm.delete(c)
            idle()

            // Tap Save on edited A while delete(c) holds libraryLock, then open B before Save acquires the lock.
            vm.save()
            idle()
            vm.open(b)
            idle()
            assertEquals(b, vm.state.value.editor)

            gate.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 2 && vm.state.value.saved.firstOrNull { it.id == a.id }?.strokeCode() == "DUD-D-D-" })
            vm.flush()

            val onDisk = StrumPatternStore(file).load().patterns
            assertEquals(2, onDisk.size)
            assertEquals("DUD-D-D-", onDisk.single { it.id == a.id }.strokeCode())
            assertEquals("A", onDisk.single { it.id == a.id }.name)
            assertEquals("DUDUDUDU", onDisk.single { it.id == b.id }.strokeCode())
            assertEquals("B", onDisk.single { it.id == b.id }.name)
            // Editor stays on B, clean and untouched.
            assertEquals(b, vm.state.value.editor)
            assertEquals(b.id, vm.state.value.editingSaved?.id)
            assertFalse(vm.state.value.unsaved)
        } finally {
            gate.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun renameTappedWhileWriteIsInFlightRenamesOriginalPatternEvenAfterOpeningAnother() {
        val executor = Executors.newSingleThreadExecutor()
        val gate1 = CountDownLatch(1)
        val gate2 = CountDownLatch(1)
        try {
            val vm = viewModel(io = executor.asCoroutineDispatcher())
            assertTrue(waitUntil { idle(); vm.state.value.loaded })
            vm.save("A")
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 1 })
            vm.newPattern()
            vm.alternate()
            vm.save("B")
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 2 })
            vm.newPattern()
            vm.save("C")
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 3 })
            vm.flush()

            val a = vm.state.value.saved.single { it.name == "A" }
            val b = vm.state.value.saved.single { it.name == "B" }
            val c = vm.state.value.saved.single { it.name == "C" }

            // Open A, hold an in-flight write on libraryLock, tap Rename on A, then open B.
            vm.open(a)
            executor.execute { gate1.await() }
            vm.delete(c)
            idle()
            vm.rename("A Renamed")
            idle()
            vm.open(b)
            idle()

            gate1.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.firstOrNull { it.id == a.id }?.name == "A Renamed" })
            vm.flush()

            val onDisk = StrumPatternStore(file).load().patterns
            assertEquals("A Renamed", onDisk.single { it.id == a.id }.name)
            assertEquals("B", onDisk.single { it.id == b.id }.name)
            assertEquals(b, vm.state.value.editor)
            assertEquals(b.id, vm.state.value.editingSaved?.id)

            // Also verify switching to a starter (editingSaved == null) after Rename still renames B rather than no-oping.
            executor.execute { gate2.await() }
            vm.save(asNew = true) // holds libraryLock on disk write
            idle()
            vm.rename("B Renamed")
            idle()
            vm.open(StarterPatterns.first())
            idle()

            gate2.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.firstOrNull { it.id == b.id }?.name == "B Renamed" })
            vm.flush()

            assertEquals("B Renamed", StrumPatternStore(file).load().patterns.single { it.id == b.id }.name)
            assertEquals(StarterPatterns.first(), vm.state.value.editor)
        } finally {
            gate1.countDown()
            gate2.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun deleteTappedWhileSaveIsInFlightRemovesNewRevisionAndUndoRestoresSavedStrokes() {
        val executor = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        try {
            val vm = viewModel(io = executor.asCoroutineDispatcher())
            assertTrue(waitUntil { idle(); vm.state.value.loaded })
            vm.clear()
            vm.cycle(0); vm.cycle(2); vm.cycle(4); vm.cycle(6) // D-D-D-D-
            vm.save("A")
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 1 })
            vm.flush()

            val stalePreSave = vm.state.value.editingSaved!!
            assertEquals("D-D-D-D-", stalePreSave.strokeCode())

            // Edit A to DUDUDUDU and start Save while disk IO is blocked.
            vm.alternate()
            assertEquals("DUDUDUDU", vm.state.value.editor.strokeCode())
            executor.execute { gate.await() }
            vm.save()
            idle()
            // Save is in flight holding libraryLock; UI state still shows the older pre-save revision.
            assertEquals("D-D-D-D-", vm.state.value.editingSaved?.strokeCode())

            // Tap Delete passing the stale pre-save pattern from UI state while Save is in flight.
            vm.delete(stalePreSave)
            idle()

            gate.countDown()
            assertTrue(waitUntil { idle(); vm.inbox.any { it.text == "Deleted A" } })
            vm.flush()

            // Newly saved revision was removed from memory and disk.
            assertTrue(vm.state.value.saved.isEmpty())
            assertTrue(StrumPatternStore(file).load().patterns.isEmpty())

            // Undo must restore the newly saved strokes (DUDUDUDU), not the stale pre-save strokes (D-D-D-D-).
            val deletedMsg = vm.inbox.last { it.text == "Deleted A" }
            deletedMsg.undo!!()
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 1 })
            vm.flush()

            val restored = vm.state.value.saved.single()
            assertEquals(stalePreSave.id, restored.id)
            assertEquals("DUDUDUDU", restored.strokeCode())
            assertEquals("DUDUDUDU", StrumPatternStore(file).load().patterns.single().strokeCode())
            assertEquals("DUDUDUDU", vm.state.value.editingSaved?.strokeCode())
            assertFalse(vm.state.value.unsaved)
        } finally {
            gate.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun rapidDoubleTapSaveOnFreshDraftUpdatesSinglePatternWithoutDuplicates() {
        val executor = Executors.newSingleThreadExecutor()
        val gate1 = CountDownLatch(1)
        val gate2 = CountDownLatch(1)
        try {
            val vm = viewModel(io = executor.asCoroutineDispatcher())
            assertTrue(waitUntil { idle(); vm.state.value.loaded })

            // Case 1: pure rapid double-tap on a fresh unsaved pattern while the first write is in flight.
            vm.cycle(1) // DUDU-UDU
            assertEquals("DUDU-UDU", vm.state.value.editor.strokeCode())
            assertNull(vm.state.value.editingSaved)
            executor.execute { gate1.await() }
            vm.save()
            idle()
            assertNull("first save still in flight", vm.state.value.editingSaved)
            assertTrue("Save button stays enabled while first write is in flight", vm.state.value.canSave)
            vm.save()
            idle()

            gate1.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 1 && !vm.state.value.unsaved })
            vm.flush()

            assertEquals("zero duplicate patterns in memory", 1, vm.state.value.saved.size)
            val onDisk1 = StrumPatternStore(file).load().patterns
            assertEquals("zero duplicate patterns on disk", 1, onDisk1.size)
            val firstSaved = onDisk1.single()
            assertEquals("DUDU-UDU", firstSaved.strokeCode())
            assertEquals(firstSaved.id, vm.state.value.editingSaved?.id)
            assertFalse(vm.state.value.unsaved)

            // Case 2: fresh unsaved pattern with an edit between two rapid ordinary save() taps while write #1 is in flight.
            vm.newPattern()
            vm.clear()
            vm.cycle(0); vm.cycle(2) // D-D-----
            assertEquals("D-D-----", vm.state.value.editor.strokeCode())
            assertNull(vm.state.value.editingSaved)
            executor.execute { gate2.await() }
            vm.save()
            idle()
            assertNull(vm.state.value.editingSaved)
            vm.cycle(4); vm.cycle(6) // D-D-D-D-
            assertEquals("D-D-D-D-", vm.state.value.editor.strokeCode())
            vm.save()
            idle()

            gate2.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.editingSaved?.strokeCode() == "D-D-D-D-" && !vm.state.value.unsaved })
            vm.flush()

            assertEquals("still only one pattern created for the second fresh draft", 2, vm.state.value.saved.size)
            val onDisk2 = StrumPatternStore(file).load().patterns
            assertEquals(2, onDisk2.size)
            val secondSaved = onDisk2.single { it.id != firstSaved.id }
            assertEquals("D-D-D-D-", secondSaved.strokeCode())
            assertEquals(secondSaved.id, vm.state.value.editingSaved?.id)
            assertFalse(vm.state.value.unsaved)

            // Save copy (asNew = true) still intentionally creates a separate pattern with a fresh UUID.
            vm.save(asNew = true)
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 3 })
            vm.flush()
            val onDisk3 = StrumPatternStore(file).load().patterns
            assertEquals(3, onDisk3.size)
            assertEquals(3, onDisk3.map { it.id }.toSet().size)
        } finally {
            gate1.countDown()
            gate2.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun queuedSaveCompletionNeverOverwritesLaterDraftRenameEvenMatchingAutoName() {
        val executor = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        try {
            val vm = viewModel(io = executor.asCoroutineDispatcher())
            assertTrue(waitUntil { idle(); vm.state.value.loaded })
            assertEquals("", vm.state.value.editor.name)
            assertNull(vm.state.value.editingSaved)

            // Queue Save #1 on an unnamed fresh draft while disk IO is blocked.
            executor.execute { gate.await() }
            vm.save()
            idle()
            assertNull(vm.state.value.editingSaved)

            // Rename to "Foo", queue Save #2, then rename to "Pattern 1" (colliding with Save #1's auto-name).
            vm.rename("Foo")
            idle()
            vm.save()
            idle()
            vm.rename("Pattern 1")
            idle()
            assertEquals("Pattern 1", vm.state.value.editor.name)

            // Let both queued writes complete.
            gate.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.singleOrNull()?.name == "Foo" })
            vm.flush()

            // Editor keeps the newer rename "Pattern 1" and stays dirty; library has 1 pattern named "Foo".
            assertEquals("Pattern 1", vm.state.value.editor.name)
            assertTrue("editor remains dirty", vm.state.value.dirty)
            assertTrue("editor remains unsaved", vm.state.value.unsaved)
            assertTrue("Save remains enabled for the newer name", vm.state.value.canSave)
            assertEquals(1, vm.state.value.saved.size)
            assertEquals("Foo", vm.state.value.saved.single().name)
            val onDisk1 = StrumPatternStore(file).load().patterns
            assertEquals(1, onDisk1.size)
            assertEquals("Foo", onDisk1.single().name)
            val savedId = onDisk1.single().id
            assertEquals(savedId, vm.state.value.editingSaved?.id)
            assertEquals(savedId, vm.state.value.editor.id)

            // Saving once more updates that single pattern in place to "Pattern 1" and clears dirty state.
            vm.save()
            assertTrue(waitUntil { idle(); vm.state.value.saved.singleOrNull()?.name == "Pattern 1" && !vm.state.value.unsaved })
            vm.flush()
            assertEquals(1, vm.state.value.saved.size)
            assertEquals(savedId, vm.state.value.saved.single().id)
            assertEquals("Pattern 1", vm.state.value.saved.single().name)
            assertEquals("Pattern 1", StrumPatternStore(file).load().patterns.single().name)
            assertEquals("Pattern 1", vm.state.value.editor.name)
            assertFalse(vm.state.value.unsaved)
            assertFalse(vm.state.value.canSave)
        } finally {
            gate.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun reopeningSamePatternDuringInFlightSaveRefreshesEditorSourceAndPlayer() {
        val executor = Executors.newSingleThreadExecutor()
        val gate1 = CountDownLatch(1)
        val gate2 = CountDownLatch(1)
        val gate3 = CountDownLatch(1)
        try {
            val engine = CapturingEngine()
            val vm = viewModel(io = executor.asCoroutineDispatcher(), engine = engine)
            assertTrue(waitUntil { idle(); vm.state.value.loaded })
            vm.clear()
            vm.cycle(0); vm.cycle(2); vm.cycle(4); vm.cycle(6) // D-D-D-D-
            vm.save("A")
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 1 })
            vm.flush()

            val initial = vm.state.value.saved.single()
            assertEquals("D-D-D-D-", initial.strokeCode())

            // Case 1: edit A -> Save (write blocked) -> reopen stale A while playing -> unblock write.
            vm.alternate() // DUDUDUDU
            assertEquals("DUDUDUDU", vm.state.value.editor.strokeCode())
            executor.execute { gate1.await() }
            vm.save()
            idle()
            vm.open(initial)
            vm.listen()
            idle()
            assertEquals("D-D-D-D-", vm.state.value.editor.strokeCode())
            assertEquals("D-D-D-D-", vm.state.value.source?.strokeCode())
            assertEquals(1, engine.scripts.size)
            assertEquals("D-D-D-D-", engine.scripts.last().playedStrokeCode(8))

            gate1.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.single().strokeCode() == "DUDUDUDU" })
            vm.flush()

            assertEquals("DUDUDUDU", vm.state.value.source?.strokeCode())
            assertEquals("DUDUDUDU", vm.state.value.editor.strokeCode())
            assertEquals("DUDUDUDU", vm.state.value.editingSaved?.strokeCode())
            assertFalse(vm.state.value.unsaved)
            assertFalse(vm.state.value.dirty)
            assertFalse(vm.state.value.canSave)
            assertEquals(1, engine.scripts.size)
            assertEquals("DUDUDUDU", engine.scripts.last().playedStrokeCode(8))

            // Case 2: same reopen race when the in-flight save changes bar shape (4 beats -> 3 beats) while playing.
            val fourBeat = vm.state.value.saved.single()
            vm.setBeats(3) // DUDUDU
            assertEquals("DUDUDU", vm.state.value.editor.strokeCode())
            executor.execute { gate2.await() }
            vm.save()
            idle()
            vm.open(fourBeat)
            idle()
            assertEquals(4, vm.state.value.editor.beats)
            val startsBeforeShapeSync = engine.scripts.size

            gate2.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.single().beats == 3 })
            vm.flush()

            assertEquals(3, vm.state.value.source?.beats)
            assertEquals("DUDUDU", vm.state.value.source?.strokeCode())
            assertEquals(3, vm.state.value.editor.beats)
            assertEquals("DUDUDU", vm.state.value.editor.strokeCode())
            assertFalse(vm.state.value.unsaved)
            assertEquals(startsBeforeShapeSync + 1, engine.scripts.size)
            assertEquals("DUDUDU", engine.scripts.last().playedStrokeCode(6))

            // Case 3: reopen stale A during in-flight save, then edit again before write completes -> keep newer edits dirty.
            val threeBeat = vm.state.value.saved.single()
            vm.clear()
            vm.cycle(0); vm.cycle(2); vm.cycle(4) // D-D-D-
            assertEquals("D-D-D-", vm.state.value.editor.strokeCode())
            executor.execute { gate3.await() }
            vm.save()
            idle()
            vm.open(threeBeat) // DUDUDU
            vm.cycle(1) // U -> D
            vm.cycle(1) // D -> Rest (D-DUDU)
            assertEquals("D-DUDU", vm.state.value.editor.strokeCode())

            gate3.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.single().strokeCode() == "D-D-D-" })
            vm.flush()

            assertEquals("D-D-D-", vm.state.value.source?.strokeCode())
            assertEquals("D-D-D-", vm.state.value.editingSaved?.strokeCode())
            assertEquals("D-DUDU", vm.state.value.editor.strokeCode())
            assertTrue("newer edits stay unsaved against the newly saved source", vm.state.value.unsaved)
            assertTrue(vm.state.value.dirty)
            assertTrue(vm.state.value.canSave)
            assertEquals("D-DUDU", engine.scripts.last().playedStrokeCode(6))
        } finally {
            gate1.countDown()
            gate2.countDown()
            gate3.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun reopeningSamePatternDuringInFlightRenameSyncsSourceAndEditor() {
        val executor = Executors.newSingleThreadExecutor()
        val gate1 = CountDownLatch(1)
        val gate2 = CountDownLatch(1)
        try {
            val vm = viewModel(io = executor.asCoroutineDispatcher())
            assertTrue(waitUntil { idle(); vm.state.value.loaded })
            vm.clear()
            vm.cycle(0); vm.cycle(2); vm.cycle(4); vm.cycle(6) // D-D-D-D-
            vm.save("Old")
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 1 })
            vm.flush()

            val oldPattern = vm.state.value.saved.single()

            // Clean reopen during in-flight rename updates both source and editor to the new name.
            executor.execute { gate1.await() }
            vm.rename("New")
            idle()
            vm.open(oldPattern)
            idle()
            assertEquals("Old", vm.state.value.editor.name)

            gate1.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.single().name == "New" })
            vm.flush()

            assertEquals("New", vm.state.value.source?.name)
            assertEquals("New", vm.state.value.editor.name)
            assertEquals("New", vm.state.value.editingSaved?.name)
            assertFalse(vm.state.value.unsaved)
            assertFalse(vm.state.value.dirty)

            // Reopen and edit strokes during in-flight rename keeps newer strokes dirty with the new name.
            val newPattern = vm.state.value.saved.single()
            executor.execute { gate2.await() }
            vm.rename("Final")
            idle()
            vm.open(newPattern)
            vm.cycle(1) // DUD-D-D-
            idle()

            gate2.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.single().name == "Final" })
            vm.flush()

            assertEquals("Final", vm.state.value.source?.name)
            assertEquals("D-D-D-D-", vm.state.value.source?.strokeCode())
            assertEquals("Final", vm.state.value.editor.name)
            assertEquals("DUD-D-D-", vm.state.value.editor.strokeCode())
            assertTrue(vm.state.value.unsaved)
            assertTrue(vm.state.value.canSave)
        } finally {
            gate1.countDown()
            gate2.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun discardUndoPreservesCompletedRenameAndRestoresStrokeEdits() {
        val executor = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        try {
            val vm = viewModel(io = executor.asCoroutineDispatcher())
            assertTrue(waitUntil { idle(); vm.state.value.loaded })
            vm.clear()
            vm.cycle(0); vm.cycle(2); vm.cycle(4); vm.cycle(6) // D-D-D-D-
            vm.save("Old")
            assertTrue(waitUntil { idle(); vm.state.value.saved.size == 1 })
            vm.flush()

            val oldId = vm.state.value.saved.single().id!!

            // Edit a stroke on saved pattern "Old", trigger rename to "New" while blocked on disk write,
            // then open a starter pattern before the rename write completes.
            vm.cycle(1) // DUD-D-D-
            assertEquals("DUD-D-D-", vm.state.value.editor.strokeCode())
            assertTrue(vm.state.value.dirty)

            executor.execute { gate.await() }
            vm.rename("New")
            idle()
            vm.open(StarterPatterns.first())
            idle()
            assertEquals(StarterPatterns.first(), vm.state.value.editor)

            val discard = vm.inbox.last { it.text == "Discarded unsaved changes to Old" }
            assertNotNull(discard.undo)

            // Unblock the rename write so saved now holds "New".
            gate.countDown()
            assertTrue(waitUntil { idle(); vm.state.value.saved.single().name == "New" })
            vm.flush()
            assertEquals("New", StrumPatternStore(file).load().patterns.single().name)

            // Undo the discard: restored editor adopts the completed rename "New" while keeping the stroke edit.
            discard.undo!!()
            idle()
            assertEquals("New", vm.state.value.editor.name)
            assertEquals("DUD-D-D-", vm.state.value.editor.strokeCode())
            assertEquals(oldId, vm.state.value.editor.id)
            assertEquals("New", vm.state.value.source?.name)
            assertEquals("New", vm.state.value.editingSaved?.name)
            assertTrue(vm.state.value.unsaved)
            assertTrue(vm.state.value.canSave)

            // Saving preserves "New" and writes the restored stroke edit to disk and saved state.
            vm.save()
            assertTrue(waitUntil { idle(); !vm.state.value.unsaved })
            vm.flush()

            val saved = vm.state.value.saved.single()
            assertEquals(oldId, saved.id)
            assertEquals("New", saved.name)
            assertEquals("DUD-D-D-", saved.strokeCode())
            val onDisk = StrumPatternStore(file).load().patterns.single()
            assertEquals(oldId, onDisk.id)
            assertEquals("New", onDisk.name)
            assertEquals("DUD-D-D-", onDisk.strokeCode())
            assertEquals("New", vm.state.value.editor.name)
            assertEquals("DUD-D-D-", vm.state.value.editor.strokeCode())
            assertFalse(vm.state.value.unsaved)
            assertFalse(vm.state.value.dirty)
        } finally {
            gate.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun discardUndoAfterDeletingSavedPatternDetachesDraftCleanly() {
        val vm = viewModel()
        vm.clear()
        vm.cycle(0); vm.cycle(2); vm.cycle(4); vm.cycle(6) // D-D-D-D-
        vm.save("Old")
        vm.flush()

        val old = vm.state.value.saved.single()
        vm.cycle(1) // DUD-D-D-
        vm.open(StarterPatterns.first())
        val discard = vm.inbox.last { it.text == "Discarded unsaved changes to Old" }

        // Delete the original saved pattern while the discard Undo is still pending.
        vm.delete(old)
        vm.flush()
        assertTrue(vm.state.value.saved.isEmpty())

        // Undoing the discard restores the strokes as a clean, detached unsaved draft without a stale id.
        discard.undo!!()
        assertNull(vm.state.value.source)
        assertNull(vm.state.value.editor.id)
        assertNull(vm.state.value.editingSaved)
        assertEquals("Old", vm.state.value.editor.name)
        assertEquals("DUD-D-D-", vm.state.value.editor.strokeCode())
        assertTrue(vm.state.value.unsaved)
        assertTrue(vm.state.value.canSave)
        assertNull(app.getSharedPreferences(StrummingViewModel.PrefsName, Context.MODE_PRIVATE).getString("open", null))

        // Saving creates a fresh saved pattern with the restored name and strokes.
        vm.save()
        vm.flush()
        val recreated = vm.state.value.saved.single()
        assertNotEquals(old.id, recreated.id)
        assertEquals("Old", recreated.name)
        assertEquals("DUD-D-D-", recreated.strokeCode())
        assertEquals(listOf(recreated), StrumPatternStore(file).load().patterns)
        assertFalse(vm.state.value.unsaved)
    }

    // ---- Review regressions: stale callbacks ---------------------------------------------------------------------

    /** Records what each start asked for, and plays nothing. */
    private class CapturingEngine : PracticeEngine(PracticeSampleRate, FakeSinks()) {
        val scripts = mutableListOf<StepScript>()
        val failures = mutableListOf<() -> Unit>()
        val finishes = mutableListOf<(com.celestiallemon.tuner.practice.PracticeSummary) -> Unit>()
        private var id = 0L
        override fun start(
            script: StepScript,
            bpm: Int,
            onFinished: (com.celestiallemon.tuner.practice.PracticeSummary) -> Unit,
            onFailure: () -> Unit,
        ): Long {
            scripts += script
            finishes += onFinished
            failures += onFailure
            return ++id
        }
        override fun stop() {}
        override fun playhead(): PracticePlayhead? = null
    }

    private fun StepScript.playedStrokeCode(stepCount: Int): String =
        (0 until stepCount).map { slot -> (cue(countInSteps.toLong() + slot).tag as StrumDir).code }.joinToString("")

    @Test
    fun aStaleStreamsFailureCannotStopTheNewOne() {
        val engine = CapturingEngine()
        val vm = viewModel(engine = engine)
        vm.listen()
        vm.practice() // restarts: the Listen stream is gone
        assertEquals(2, engine.failures.size)
        engine.failures[0]()
        assertEquals(StrumPlayMode.Practice, vm.state.value.mode)
        assertNull(vm.state.value.playbackError)
        assertTrue(vm.inbox.isEmpty())
        // The current stream's failure does stop it, and records the notice atomically.
        engine.failures[1]()
        assertEquals(StrumPlayMode.Stopped, vm.state.value.mode)
        assertEquals(StrummingViewModel.PlaybackFailureMessage, vm.state.value.playbackError)
        assertTrue(vm.inbox.isEmpty())
        // And after Stop, even the latest stream can't report.
        vm.listen()
        assertNull(vm.state.value.playbackError)
        vm.stop()
        engine.failures[2]()
        assertNull(vm.state.value.playbackError)
        assertTrue(vm.inbox.isEmpty())
    }

    @Test
    fun stalePlaybackFailureCannotPostNoticeAfterRestartStopOrClear() {
        val engine = CapturingEngine()
        val vm = viewModel(engine = engine)
        val observed = mutableListOf<StrummingUiState>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch {
            vm.state.collect { synchronized(observed) { observed += it } }
        }
        try {
            // Restart before session 0 fails: session 0's callback must not leak a notice into session 1.
            vm.listen()
            val session1 = vm.state.value.session
            vm.practice()
            val session2 = vm.state.value.session
            engine.failures[0]()
            assertEquals(StrumPlayMode.Practice, vm.state.value.mode)
            assertNull(vm.state.value.playbackError)

            // Current session 2 fails atomically; stale dismiss is ignored while matching dismiss clears it.
            engine.failures[1]()
            assertEquals(StrumPlayMode.Stopped, vm.state.value.mode)
            assertEquals(StrummingViewModel.PlaybackFailureMessage, vm.state.value.playbackError)
            vm.dismissPlaybackError(session1)
            assertEquals(StrummingViewModel.PlaybackFailureMessage, vm.state.value.playbackError)
            vm.dismissPlaybackError(session2)
            assertNull(vm.state.value.playbackError)

            // Session 3 fails, then restart immediately clears the notice without needing explicit dismiss.
            vm.listen()
            engine.failures[2]()
            assertEquals(StrummingViewModel.PlaybackFailureMessage, vm.state.value.playbackError)
            vm.practice()
            assertEquals(StrumPlayMode.Practice, vm.state.value.mode)
            assertNull(vm.state.value.playbackError)
            vm.stop()
            engine.failures[3]()
            assertEquals(StrumPlayMode.Stopped, vm.state.value.mode)
            assertNull(vm.state.value.playbackError)

            // Session 5 is cleared via onCleared(), then fails late: no notice posted after clear.
            vm.listen()
            val startsBeforeClear = engine.failures.size
            stores.last().clear()
            engine.failures.last()()
            vm.listen()
            assertEquals(startsBeforeClear, engine.failures.size)
            assertEquals(StrumPlayMode.Stopped, vm.state.value.mode)
            assertNull(vm.state.value.playbackError)
            assertTrue(vm.inbox.isEmpty())

            // Every emitted state with a playbackError must already be Stopped (atomic transition).
            val snapshots = synchronized(observed) { observed.toList() }
            assertTrue(snapshots.none { it.playing && it.playbackError != null })
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun playbackStartedDuringInitialLoadSyncsToRestoredPattern() {
        val executor = Executors.newSingleThreadExecutor()
        val gate1 = CountDownLatch(1)
        val gate2 = CountDownLatch(1)
        try {
            // Case 1: same bar shape (4 beats, 8ths) with distinct strokes while Listen is already running.
            val savedEighth = grid("saved-8th", "Quarters", "D-D-D-D-", beats = 4, sub = Subdivision.Eighth, at = 10)
            StrumPatternStore(file).save(listOf(savedEighth))
            app.getSharedPreferences(StrummingViewModel.PrefsName, Context.MODE_PRIVATE)
                .edit().putString("open", savedEighth.id).commit()

            executor.execute { gate1.await() }
            val engine1 = CapturingEngine()
            val vm1 = viewModel(io = executor.asCoroutineDispatcher(), engine = engine1)
            assertFalse(vm1.state.value.loaded)
            assertEquals("D-DU-UDU", vm1.state.value.editor.strokeCode())

            vm1.listen()
            assertEquals(StrumPlayMode.Listen, vm1.state.value.mode)
            assertEquals(1, engine1.scripts.size)
            assertEquals("D-DU-UDU", engine1.scripts.last().playedStrokeCode(8))

            gate1.countDown()
            assertTrue(waitUntil { idle(); vm1.state.value.loaded })
            vm1.flush()

            assertEquals(savedEighth, vm1.state.value.editor)
            assertEquals(StrumPlayMode.Listen, vm1.state.value.mode)
            assertEquals("same bar shape updates live without restarting", 1, engine1.scripts.size)
            assertEquals("D-D-D-D-", engine1.scripts.last().playedStrokeCode(8))

            // Case 2: different bar shape (3 beats, 8ths) while Play along (Practice) is already running.
            val savedWaltz = grid("saved-waltz", "Waltz", "D-DUDU", beats = 3, sub = Subdivision.Eighth, at = 20)
            StrumPatternStore(file).save(listOf(savedWaltz))
            app.getSharedPreferences(StrummingViewModel.PrefsName, Context.MODE_PRIVATE)
                .edit().putString("open", savedWaltz.id).commit()

            executor.execute { gate2.await() }
            val engine2 = CapturingEngine()
            val vm2 = viewModel(io = executor.asCoroutineDispatcher(), engine = engine2)
            assertFalse(vm2.state.value.loaded)

            vm2.practice()
            assertEquals(StrumPlayMode.Practice, vm2.state.value.mode)
            assertEquals(8, vm2.state.value.playingCountIn)
            assertEquals(1, engine2.scripts.size)

            gate2.countDown()
            assertTrue(waitUntil { idle(); vm2.state.value.loaded })
            vm2.flush()

            assertEquals(savedWaltz, vm2.state.value.editor)
            assertEquals(StrumPlayMode.Practice, vm2.state.value.mode)
            assertEquals(6, vm2.state.value.playingCountIn)
            assertEquals("different bar shape restarts stream with restored shape", 2, engine2.scripts.size)
            assertEquals(6, engine2.scripts.last().countInSteps)
            assertEquals("D-DUDU", engine2.scripts.last().playedStrokeCode(6))
        } finally {
            gate1.countDown()
            gate2.countDown()
            executor.shutdownNow()
        }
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

    @Test
    fun activeTileShowsQueuedStrokeEvenAfterLiveEdit() {
        val sr = PracticeSampleRate
        // Editor already shows Up on slot 1 ("&"), while the queued mark currently sounding is Down.
        val edited = StrumGrid(null, "", 4, Subdivision.Eighth, parseStrokes("DUDDDDDD")!!)
        val playhead = { PracticePlayhead(24_010L, StepMark(1L, 24_000L, 24_000L, 120, tag = StrumDir.Down), 0L, null, sr) }
        compose.setContent {
            CompositionLocalProvider(LocalStillFrames provides true) {
                FretwiseTheme {
                    StrummingScreen(
                        state = StrummingUiState(loaded = true, editor = edited, mode = StrumPlayMode.Listen, playingCountIn = 0, bpm = 120),
                        playhead = playhead,
                        actions = StrummingActions(),
                        onBack = {},
                    )
                }
            }
        }
        compose.onNodeWithContentDescription("Slot 2, &: down").assertExists()
        compose.onNodeWithContentDescription("Slot 2, &: up").assertDoesNotExist()
    }
}
