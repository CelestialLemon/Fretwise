package com.celestiallemon.tuner

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celestiallemon.tuner.metronome.MetronomeViewModel
import com.celestiallemon.tuner.practice.ChordChangesViewModel
import com.celestiallemon.tuner.practice.StrummingViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Walks the real app from the Practice tab, the way it is used: into the standalone drills and back, and into the
 * song-linked tools, which must be unchanged.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [36], qualifiers = "w392dp-h850dp-xxhdpi")
class PracticeEntryTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var scenario: ActivityScenario<MainActivity>

    @Before
    fun launch() {
        app.getSharedPreferences("app", Context.MODE_PRIVATE).edit().clear().commit()
        val intent = Intent(app, MainActivity::class.java).putExtra("tab", "Practice")
        scenario = ActivityScenario.launch(intent)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Chord changes")).fetchSemanticsNodes().isNotEmpty() }
    }

    @After
    fun close() = scenario.close()

    private inline fun <reified T : androidx.lifecycle.ViewModel> vm(): T {
        var out: T? = null
        scenario.onActivity { out = ViewModelProvider(it)[T::class.java] }
        return out!!
    }

    private fun systemBack() = scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }

    @Test
    fun practiceTabOpensChordChangesAndStrummingAndComesBack() {
        compose.onNodeWithText("Chord changes").performScrollTo().performClick()
        compose.onNodeWithText("Start 1-minute drill").assertExists()
        compose.onNodeWithText("1 minute · a change on every beat").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Strumming").performScrollTo().performClick()
        compose.onNodeWithText("Listen").assertExists()
        compose.onNodeWithText("Play along").assertExists()
        systemBack()
        compose.onNodeWithText("Chord changes").assertExists()
        compose.onNodeWithText("Metronome").assertExists()
    }

    @Test
    fun songLinkedToolsStillOpenAsBefore() {
        // Chords opens the song-aware chord practice, with its progression and pair drills.
        compose.onNodeWithText("Chords").performScrollTo().performClick()
        compose.onNodeWithText("Progression").assertExists()
        compose.onNodeWithText("Pair drill").assertExists()
        compose.onNodeWithText("Start drill").performScrollTo().assertExists()
        systemBack()
        compose.onNodeWithText("Metronome").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back").assertExists()
        systemBack()
        compose.onNodeWithText("Chord changes").assertExists()
    }

    @Test
    fun leavingADrillStopsItsSound() {
        val chords = vm<ChordChangesViewModel>()
        val strumming = vm<StrummingViewModel>()
        val metronome = vm<MetronomeViewModel>()

        compose.onNodeWithText("Chord changes").performScrollTo().performClick()
        compose.runOnIdle { chords.start() }
        compose.runOnIdle { assertTrue(chords.state.value.running || chords.state.value.result != null || chords.state.value.failed) }
        // Back: the drill stops, before the screen has even finished animating away.
        systemBack()
        compose.runOnIdle {
            assertFalse(chords.state.value.running)
            assertFalse(chords.engine.isRunning)
        }

        compose.onNodeWithText("Strumming").performScrollTo().performClick()
        compose.runOnIdle { strumming.listen() }
        // Switching to the Tuner tab stops it too.
        compose.onNodeWithText("Tuner").performClick()
        compose.runOnIdle {
            assertFalse(strumming.state.value.playing)
            assertFalse(strumming.engine.isRunning)
        }

        // Back on the Practice tab, the Strumming screen is where it was, silent until asked.
        compose.onNodeWithText("Practice").performClick()
        compose.onNodeWithText("Listen").assertExists()
        compose.runOnIdle { assertFalse(strumming.state.value.playing) }
        // And the app leaving the screen stops it too.
        compose.runOnIdle { strumming.listen() }
        scenario.moveToState(Lifecycle.State.CREATED)
        assertFalse(strumming.engine.isRunning)
        assertFalse(metronome.state.value.playing)
    }

    @Test
    fun standaloneDrillsDoNotTouchSongsOrTheMetronome() {
        val metronome = vm<MetronomeViewModel>()
        compose.runOnIdle { metronome.setBpm(97) }
        compose.onNodeWithText("Chord changes").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Faster").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Strumming").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Slower").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(97, metronome.state.value.bpm)
            assertEquals(97, metronome.engine.bpm)
            assertEquals(61, vm<ChordChangesViewModel>().state.value.bpm)
            assertEquals(79, vm<StrummingViewModel>().state.value.bpm)
        }
        val repertoire = File(app.filesDir, "repertoire.json")
        val before = if (repertoire.exists()) repertoire.readText() else null
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { }
        assertEquals(before, if (repertoire.exists()) repertoire.readText() else null)
    }
}
