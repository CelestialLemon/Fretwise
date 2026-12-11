package com.celestiallemon.tuner

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celestiallemon.tuner.metronome.MetronomeViewModel
import com.celestiallemon.tuner.metronome.TimeSignature
import com.celestiallemon.tuner.practice.ChordChangesViewModel
import com.celestiallemon.tuner.practice.PracticeEngine
import com.celestiallemon.tuner.practice.StrumPlayMode
import com.celestiallemon.tuner.practice.StrummingViewModel
import com.celestiallemon.tuner.repertoire.RepertoireViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.roundToInt

/**
 * Walks the real app from the Practice tab, the way it is used: tapping the real buttons, with the production audio
 * code writing to an [android.media.AudioTrack] that plays in real time ([RealtimeAudioTrack]). Each drill must
 * really start sounding (samples reach the track; a failed audio init fails the test) and must really stop (the
 * stream is released and nothing more is written) on Stop, Back, a tab switch, ON_PAUSE and ON_STOP.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [36], qualifiers = "w392dp-h850dp-xxhdpi", shadows = [RealtimeAudioTrack::class])
class PracticeEntryTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var scenario: ActivityScenario<MainActivity>

    @Before
    fun launch() {
        RealtimeAudioTrack.reset()
        // AndroidX caches the first Application in AndroidViewModelFactory across tests in the same Robolectric
        // sandbox; clear it so each test's ViewModels use this test's fresh filesDir and SharedPreferences.
        ViewModelProvider.AndroidViewModelFactory::class.java.declaredFields
            .filter {
                java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    ViewModelProvider.AndroidViewModelFactory::class.java.isAssignableFrom(it.type)
            }
            .forEach { it.isAccessible = true; it.set(null, null) }
        // A fresh install: no songs yet, so the bundled charts are seeded as songs.
        File(app.filesDir, "repertoire.json").delete()
        app.getSharedPreferences("app", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("practice_time", Context.MODE_PRIVATE).edit().clear().commit()
        val intent = Intent(app, MainActivity::class.java).putExtra("tab", "Practice")
        scenario = ActivityScenario.launch(intent)
        val repertoire = vm<RepertoireViewModel>()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasText("Chord changes")).fetchSemanticsNodes().isNotEmpty() && repertoire.state.value.loaded
        }
    }

    @After
    fun close() {
        scenario.close()
        // Whatever a test did, closing the app leaves no stream open.
        assertTrue("every AudioTrack is released", waitUntil { RealtimeAudioTrack.liveCount == 0 })
    }

    private inline fun <reified T : androidx.lifecycle.ViewModel> vm(): T {
        var out: T? = null
        scenario.onActivity { out = ViewModelProvider(it)[T::class.java] }
        return out!!
    }

    private fun systemBack() = scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }

    /** The drill really plays: its stream opened and samples are reaching the speaker. */
    private fun assertSounding(engine: PracticeEngine, what: String) {
        compose.waitForIdle()
        assertTrue("$what: engine running", engine.isRunning)
        assertTrue("$what: samples reach the AudioTrack", waitUntil { engine.submittedFrames > RealtimeAudioTrack.BufferFrames })
        assertTrue("$what: still running once audio flows (no init failure)", engine.isRunning)
        assertEquals("$what: one stream", 1, engine.openStreams)
        assertEquals("$what: one live AudioTrack", 1, RealtimeAudioTrack.liveCount)
    }

    /** The drill is silent: the stream is released and nothing more is written to any track. */
    private fun assertSilent(engine: PracticeEngine, what: String) {
        compose.waitForIdle()
        assertFalse("$what: engine stopped", engine.isRunning)
        assertTrue("$what: stream released", waitUntil { engine.openStreams == 0 && RealtimeAudioTrack.liveCount == 0 })
        val written = RealtimeAudioTrack.framesWritten.get()
        Thread.sleep(60)
        assertEquals("$what: nothing more written", written, RealtimeAudioTrack.framesWritten.get())
    }

    @Test
    fun freePlayTimerPausesOnBackgroundAndPersistsAcrossRecreation() {
        val prefs = app.getSharedPreferences("practice_time", Context.MODE_PRIVATE)
        compose.onNodeWithText("Free play").performClick()
        compose.onNodeWithText("Pause").assertExists()
        compose.mainClock.advanceTimeBy(2600)
        scenario.moveToState(Lifecycle.State.CREATED)
        val saved = prefs.all.values.filterIsInstance<Long>().sum()
        assertTrue("saves elapsed time on pause", saved > 0L)
        scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("Resume").assertExists()
        compose.mainClock.advanceTimeBy(3000)
        compose.onNodeWithText("Finish").performClick()
        compose.onNodeWithText("Stats").performClick()
        compose.onNodeWithText("Practice mix").assertExists()
        assertEquals(saved, prefs.all.values.filterIsInstance<Long>().sum())
        scenario.recreate()
        compose.onNodeWithText("Practice mix").assertExists()
        compose.onNodeWithText("28 days").performClick()
        compose.onNodeWithText("1 of 28").assertExists()
    }

    @Test
    fun focusSongCarriesThroughToStrummingAndSilentPlay() {
        val song = vm<RepertoireViewModel>().state.value.songs.single { it.chartId == "mine" }
        compose.onNodeWithContentDescription("Change focus song").performClick()
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText("Mine"))
        compose.onNode(hasText("Mine") and hasText(song.artist) and hasClickAction()).performClick()
        compose.onNodeWithText("Strumming").performScrollTo().performClick()
        compose.onNodeWithText(song.title).assertExists()
        compose.onNodeWithText("Play song").performClick()
        compose.onNodeWithText("Start timer").performClick()
        compose.mainClock.advanceTimeBy(2000)
        compose.onNodeWithText("Pause").performClick()
        compose.onNodeWithText("Mark as practiced").performClick()
        compose.onNodeWithText("Finish").performClick()
        compose.onNodeWithText("Stats").performClick()
        compose.onNodeWithText("Most practiced").assertExists()
        compose.onNodeWithText(song.title).assertExists()
    }

    @Test
    fun practiceTabOpensChordChangesAndStrummingAndComesBack() {
        compose.onNodeWithText("Chord changes").performScrollTo().performClick()
        compose.onNodeWithText("Start 1-minute drill").assertExists()
        val selected = vm<ChordChangesViewModel>().state.value.songId
        assertEquals(vm<RepertoireViewModel>().state.value.todaySongs.first().second.id, selected)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Strumming").performScrollTo().performClick()
        compose.onNodeWithText("Listen").assertExists()
        compose.onNodeWithText("Play along").assertExists()
        systemBack()
        compose.onNodeWithText("Chord changes").assertExists()
        compose.onNodeWithText("Metronome").assertExists()
    }

    @Test
    fun chordChangesButtonsReallyStartAndStopTheSound() {
        val chords = vm<ChordChangesViewModel>()
        val metronome = vm<MetronomeViewModel>()
        compose.onNodeWithText("Chord changes").performScrollTo().performClick()

        // Start, then Stop.
        compose.onNodeWithText("Start 1-minute drill").performClick()
        assertSounding(chords.engine, "Start")
        assertFalse(chords.state.value.failed)
        assertTrue(chords.state.value.running)
        compose.onNodeWithText("Stop").performClick()
        assertSilent(chords.engine, "Stop")
        assertFalse(chords.state.value.running)

        // Start again, then Back: stopped before the screen has even animated away.
        compose.onNodeWithText("Start 1-minute drill").performClick()
        assertSounding(chords.engine, "Restart")
        systemBack()
        assertSilent(chords.engine, "Back")
        assertFalse(chords.state.value.running)
        compose.onNodeWithText("Chord changes").assertExists()

        // ON_PAUSE (something comes in front of the app) stops it too.
        compose.onNodeWithText("Chord changes").performScrollTo().performClick()
        compose.onNodeWithText("Start 1-minute drill").performClick()
        assertSounding(chords.engine, "Before pause")
        scenario.moveToState(Lifecycle.State.STARTED)
        assertSilent(chords.engine, "ON_PAUSE")
        assertFalse(chords.state.value.running)
        scenario.moveToState(Lifecycle.State.RESUMED)
        assertFalse(metronome.state.value.playing)
        assertEquals(null, chords.engine.sessionId)
    }

    @Test
    fun strummingButtonsReallyStartAndStopTheSound() {
        val strumming = vm<StrummingViewModel>()
        compose.onNodeWithText("Strumming").performScrollTo().performClick()

        // Listen, then Stop.
        compose.onNodeWithText("Listen").performClick()
        assertSounding(strumming.engine, "Listen")
        assertEquals(StrumPlayMode.Listen, strumming.state.value.mode)
        compose.onNodeWithText("Stop").performClick()
        assertSilent(strumming.engine, "Stop")
        assertFalse(strumming.state.value.playing)
        val log = app.getSharedPreferences("practice_time", Context.MODE_PRIVATE)
        assertTrue("Listen previews are excluded", log.all.isEmpty())

        // Play along, then the Tuner tab.
        compose.onNodeWithText("Play along").performClick()
        assertSounding(strumming.engine, "Play along")
        assertEquals(StrumPlayMode.Practice, strumming.state.value.mode)
        compose.onNodeWithText("Tuner").performClick()
        assertSilent(strumming.engine, "Tuner tab")
        assertTrue("Play along logged for focus song", log.all.keys.any { "/Strumming/" in it && !it.endsWith("/") })
        assertFalse(strumming.state.value.playing)

        // Back on the Practice tab the screen is where it was, silent until asked.
        compose.onNodeWithText("Practice").performClick()
        compose.onNodeWithText("Listen").assertExists()
        assertFalse(strumming.state.value.playing)

        // Listen, then Back.
        compose.onNodeWithText("Listen").performClick()
        assertSounding(strumming.engine, "Listen again")
        systemBack()
        assertSilent(strumming.engine, "Back")

        // Play along, then the app goes to the background (ON_STOP).
        compose.onNodeWithText("Strumming").performScrollTo().performClick()
        compose.onNodeWithText("Play along").performClick()
        assertSounding(strumming.engine, "Before ON_STOP")
        scenario.moveToState(Lifecycle.State.CREATED)
        assertSilent(strumming.engine, "ON_STOP")
        assertFalse(strumming.state.value.playing)
    }

    @Test
    fun aSongOpensItsOwnChordChangesAndHandsOffToPlayAlong() {
        val repertoire = vm<RepertoireViewModel>()
        val metronome = vm<MetronomeViewModel>()
        val chords = vm<ChordChangesViewModel>()
        compose.waitUntil(10_000) { repertoire.state.value.loaded && repertoire.state.value.songs.any { it.chartId == "mine" } }
        val song = repertoire.state.value.songs.single { it.chartId == "mine" }
        val chart = repertoire.state.value.charts.getValue("mine")
        assertEquals("Mine", song.title)

        compose.onNodeWithText("Songs").performClick()
        // Open the song from the list: its sheet offers the song's chord changes.
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText("Mine"))
        compose.onAllNodesWithText("Mine").onFirst().performClick()
        compose.onNodeWithText("Play Along Video").assertExists()
        compose.onNode(hasText("Chord changes") and hasClickAction() and !hasText("1-minute drill")).performClick()

        // Titled with the song, on the loops from its chart and built from its chords.
        compose.onNodeWithText("Chord changes · No capo · Key of G").assertExists()
        compose.onNodeWithText("FROM THE SONG").assertExists()
        assertEquals(song.id, chords.state.value.songId)
        assertEquals(chart.uniqueChords(), chords.state.value.palette)
        assertEquals(chart.loops.first().chords, chords.state.value.chords)

        // The drill plays on its own stream, never the metronome. Its stage animates every frame, which never
        // settles under Compose's auto-advancing test clock.
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("Start 1-minute drill").performClick()
            compose.mainClock.advanceTimeByFrame()
            assertTrue(chords.state.value.running)
            assertFalse(metronome.state.value.playing)

            // Play song: the drill stops and the play-along screen opens for this song.
            compose.onNodeWithText("Play song").performClick()
            compose.mainClock.advanceTimeByFrame()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        assertFalse(chords.state.value.running)
        assertFalse(metronome.state.value.playing)
        assertFalse(metronome.engine.isRunning)
        var started: Intent? = null
        scenario.onActivity { started = shadowOf(it).nextStartedActivityForResult?.intent }
        val intent = assertNotNull(started).let { started!! }
        assertEquals(PlayAlongActivity::class.java.name, intent.component?.className)
        assertEquals(song.id, intent.getStringExtra("song_id"))
        assertEquals("mine", intent.getStringExtra("chart_id"))
        assertEquals("Mine", intent.getStringExtra("title"))
    }

    @Test
    fun standaloneDrillsDoNotTouchSongsOrTheMetronome() {
        val metronome = vm<MetronomeViewModel>()
        val repertoire = vm<RepertoireViewModel>()
        val file = File(app.filesDir, "repertoire.json")
        compose.waitUntil(10_000) { repertoire.state.value.loaded }
        // compose.waitUntil keeps the main looper running while it waits, so the seeding save can finish.
        compose.waitUntil(10_000) { file.exists() }
        compose.runOnIdle { metronome.setBpm(97) }
        val before = file.readText()
        compose.onNodeWithContentDescription("Change focus song").performClick()
        compose.onNodeWithText("No song · free practice").performClick()
        // The tempo controls sit next to the Start/Play buttons: no scrolling needed.
        compose.onNodeWithText("Chord changes").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Faster").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Strumming").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Slower").performClick()
        compose.runOnIdle {
            assertEquals(97, metronome.state.value.bpm)
            assertEquals(97, metronome.engine.bpm)
            assertEquals(61, vm<ChordChangesViewModel>().state.value.bpm)
            assertEquals(79, vm<StrummingViewModel>().state.value.bpm)
        }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { }
        assertEquals(before, file.readText())
    }
}
