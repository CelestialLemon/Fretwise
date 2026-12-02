package com.celestiallemon.tuner

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celestiallemon.tuner.metronome.MetronomeViewModel
import com.celestiallemon.tuner.ui.ChordPracticeScreen
import com.celestiallemon.tuner.ui.FretwiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [36], qualifiers = "w392dp-h850dp-xxhdpi")
class ChordDrillTempoTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun liveDrillTempoStaysInSyncAfterStopping() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val metronome = MetronomeViewModel(app)
        val playing = mutableStateOf(false)
        // Simulate playback so the test does not depend on a device audio stream.
        compose.setContent {
            FretwiseTheme {
                ChordPracticeScreen(
                    songs = emptyList(),
                    charts = emptyMap(),
                    initialSongId = null,
                    engine = null,
                    metronomePlaying = playing.value,
                    onStartMetronome = { bpm, signature ->
                        metronome.setSignature(signature)
                        metronome.setBpm(bpm)
                        playing.value = true
                    },
                    onDrillTempoChange = metronome::setBpm,
                    onStopMetronome = { playing.value = false },
                    onBack = {},
                    onPlaySong = {},
                )
            }
        }

        compose.onNodeWithText("Start drill").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(70, metronome.state.value.bpm) }

        compose.onNodeWithText("100%").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(100, metronome.state.value.bpm)
            assertEquals(100, metronome.engine.bpm)
        }

        compose.onNodeWithContentDescription("Slower").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(95, metronome.state.value.bpm)
            assertEquals(95, metronome.engine.bpm)
        }

        compose.onNodeWithText("Stop drill").performScrollTo().performClick()
        compose.onNodeWithText("50%").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(95, metronome.state.value.bpm)
            assertEquals(95, metronome.engine.bpm)
            assertEquals(95, MetronomeViewModel(app).state.value.bpm)
        }
    }
}
