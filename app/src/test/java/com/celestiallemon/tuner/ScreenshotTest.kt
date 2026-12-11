package com.celestiallemon.tuner

import com.celestiallemon.tuner.playalong.ChartLoop
import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celestiallemon.tuner.ui.LocalStillFrames
import com.celestiallemon.tuner.ui.Palette
import com.celestiallemon.tuner.ui.PermissionScreen
import com.celestiallemon.tuner.ui.TunerScreen
import com.celestiallemon.tuner.metronome.MetronomeUiState
import com.celestiallemon.tuner.metronome.TimeSignature
import com.celestiallemon.tuner.repertoire.Level
import com.celestiallemon.tuner.repertoire.RepertoireUiState
import com.celestiallemon.tuner.repertoire.Song
import com.celestiallemon.tuner.repertoire.planDay
import com.celestiallemon.tuner.ui.AppShell
import com.celestiallemon.tuner.ui.PracticeHome
import com.celestiallemon.tuner.ui.StatsScreen
import com.celestiallemon.tuner.ui.PlayScreen
import com.celestiallemon.tuner.ui.TakeTimer
import com.celestiallemon.tuner.practice.ActivityType
import com.celestiallemon.tuner.practice.PracticeKey
import com.celestiallemon.tuner.practice.PracticeFocus
import com.celestiallemon.tuner.practice.newStrumGrid
import com.celestiallemon.tuner.ui.SongChordInfo
import com.celestiallemon.tuner.ui.ChordChangesActions
import com.celestiallemon.tuner.ui.ChordChangesScreen
import com.celestiallemon.tuner.ui.StrummingActions
import com.celestiallemon.tuner.ui.StrummingScreen
import com.celestiallemon.tuner.practice.ChordChangesUiState
import com.celestiallemon.tuner.practice.PracticePlayhead
import com.celestiallemon.tuner.practice.PracticeSampleRate
import com.celestiallemon.tuner.practice.StepMark
import com.celestiallemon.tuner.practice.StrumGrid
import com.celestiallemon.tuner.practice.StrumPlayMode
import com.celestiallemon.tuner.practice.StrummingUiState
import com.celestiallemon.tuner.practice.Subdivision
import com.celestiallemon.tuner.practice.parseStrokes
import com.celestiallemon.tuner.ui.FretwiseTheme
import com.celestiallemon.tuner.ui.MetronomeScreen
import com.celestiallemon.tuner.ui.RepertoireActions
import com.celestiallemon.tuner.ui.RepertoireScreen
import com.celestiallemon.tuner.ui.Tab
import com.celestiallemon.tuner.playalong.ChordEvent
import com.celestiallemon.tuner.playalong.SongChart
import java.time.LocalDate
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Renders the screen in sample states into `docs/screenshots/` (`./gradlew recordRoborazziDebug`). */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [36], qualifiers = "w392dp-h850dp-xxhdpi")
class ScreenshotTest {
    private fun snap(name: String, content: @Composable () -> Unit) {
        captureRoboImage("../docs/screenshots/$name.png") {
            CompositionLocalProvider(LocalStillFrames provides true) {
                FretwiseTheme {
                    Box(Modifier.fillMaxSize().background(Palette.Background).padding(top = 32.dp)) { content() }
                }
            }
        }
    }


    private val guitar = TunerUiState()

    private fun shell(name: String, tab: Tab, playing: Boolean = false, left: Int = 2, content: @Composable () -> Unit) = snap(name) {
        AppShell(tab = tab, onTab = {}, metronomePlaying = playing, songsLeftToday = left) { content() }
    }

    private fun tuner(name: String, state: TunerUiState) = shell(name, Tab.Tuner) {
        TunerScreen(state, onSelectTuning = { _, _ -> }, onA4Change = {}, onLockString = {})
    }

    @Test
    fun idle() = tuner("1-idle", guitar)

    @Test
    fun flat() = tuner(
        "2-flat",
        guitar.copy(
            reading = Reading(
                active = true, frequency = 107.6, stringIndex = 1, target = Note.parse("A2"),
                cents = -38.0, level = 0.7f, tuned = setOf(0),
            ),
        ),
    )

    @Test
    fun inTune() = tuner(
        "3-in-tune",
        guitar.copy(
            reading = Reading(
                active = true, frequency = 196.1, stringIndex = 3, target = Note.parse("G3"),
                cents = 1.0, inTune = true, level = 0.5f, tuned = setOf(0, 1, 2, 3),
            ),
        ),
    )

    @Test
    fun sharpManualDropD() {
        val dropD = Instruments.Guitar.tunings[1]
        tuner(
            "4-manual-sharp",
            guitar.copy(
                tuning = dropD, auto = false, a4 = 442.0,
                reading = Reading(active = true, frequency = 75.0, stringIndex = 0, target = dropD.strings[0], cents = 14.0, level = 0.4f),
            ),
        )
    }

    @Test
    fun bass() = tuner(
        "5-bass",
        TunerUiState(instrument = Instruments.Bass, tuning = Instruments.Bass.tunings.first()),
    )

    @Test
    fun chromatic() = tuner(
        "6-chromatic",
        TunerUiState(
            instrument = Instruments.Chromatic, tuning = Instruments.Chromatic.tunings.first(),
            reading = Reading(active = true, frequency = 551.0, target = Note.parse("C#5"), cents = -22.0),
        ),
    )

    @Test
    fun sevenString() = tuner(
        "7-seven-string",
        TunerUiState(instrument = Instruments.SevenString, tuning = Instruments.SevenString.tunings.first(),
            reading = Reading(stringIndex = 0, target = Note.parse("B1"), tuned = setOf(1, 2, 3, 4, 5, 6))),
    )

    @Test
    fun metronome() = shell("9-metronome", Tab.Practice) {
        MetronomeScreen(
            MetronomeUiState(bpm = 92, signature = TimeSignature.SixEight, songTitle = "Blackbird"),
            engine = null, onToggle = {}, onBpm = {}, onNudge = {}, onTap = {}, onSignature = {}, onBack = {},
        )
    }

    private val today = LocalDate.of(2026, 11, 13)

    private fun sample(id: String, title: String, artist: String, level: Level, bpm: Int?, vararg practiced: String) =
        Song(id, title, artist, bpm, level = level, levelSince = id.hashCode().toLong(), addedAt = 0, practiced = practiced.toList())

    private val song = sample("1", "Mine", "Taylor Swift", Level.L1, 121)
        .copy(chartId = "mine", capoLabel = "No capo", keyLabel = "Key of G", chords = listOf("C", "G", "D", "Em"))
    private val library = listOf(song, sample("2", "Love Story", "Taylor Swift", Level.L2, 119))
    private val state = RepertoireUiState(loaded = true, today = today, songs = library, plan = planDay(today, library, null))
    private val history = buildMap {
        for ((i, minutes) in listOf(18, 31, 27, 42, 0, 16, 22).withIndex()) {
            if (minutes == 0) continue
            val day = today.minusDays(i.toLong())
            val id = if (i % 2 == 1) "2" else "1"
            put(PracticeKey(day, PracticeFocus(ActivityType.Tuning)), 41000L)
            put(PracticeKey(day, PracticeFocus(ActivityType.Chords, id)), minutes * 16000L)
            put(PracticeKey(day, PracticeFocus(ActivityType.Strumming, id)), minutes * 10000L)
            put(PracticeKey(day, PracticeFocus(ActivityType.Song, id)), minutes * 34000L)
        }
    }

    @Test
    fun routine() = shell("16-practice", Tab.Practice) {
        PracticeHome(state, song, history, "Guitar · Standard", newStrumGrid(), {}, {}, {}, {}, {}, {}, {}, {}, {})
    }

    @Test
    fun stats() = shell("17-stats", Tab.Stats) { StatsScreen(history, state) }

    @Test
    fun play() = shell("18-play", Tab.Practice) {
        PlayScreen(song, chart = SongChart("mine", "Mine", events = listOf(
            ChordEvent("C", 0.0, 4.0, "Verse"), ChordEvent("G", 4.0, 4.0),
            ChordEvent("D", 8.0, 4.0), ChordEvent("Em", 12.0, 4.0),
        )), timer = TakeTimer(), done = false, onToggleDone = {}, onVideo = {}, onBack = {})
    }

    @Test
    fun repertoire() {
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
        val state = RepertoireUiState(loaded = true, songs = songs, today = today, plan = planDay(today, songs, null))
        shell("10-repertoire", Tab.Songs, left = state.todaySongs.size - state.doneToday) {
            RepertoireScreen(state, RepertoireActions())
        }
    }

    @Test
    fun repertoireEmpty() = shell("11-repertoire-empty", Tab.Songs, left = 0) {
        RepertoireScreen(RepertoireUiState(loaded = true, today = today), RepertoireActions())
    }

    @Test
    fun chordPractice() = shell("12-chords", Tab.Practice, left = 1) {
        // A song's chord changes: its loops from the chart, and its chords with their diagrams.
        ChordChangesScreen(
            ChordChangesUiState(songId = "1", palette = listOf("C", "G", "D", "Em"), chords = listOf("C", "G", "D", "Em", "D"), bpm = 80),
            playhead = { null },
            actions = ChordChangesActions(),
            onBack = {},
            song = SongChordInfo(
                title = "Mine",
                details = "No capo · Key of G",
                loops = listOf(
                    ChartLoop("Chorus", listOf("C", "G", "D", "Em", "D")),
                    ChartLoop("Verse", listOf("C", "G", "D", "Em")),
                    ChartLoop("Bridge", listOf("Em", "C", "D")),
                    ChartLoop("", listOf("Em", "D")),
                ),
                canPlay = true,
            ),
        )
    }

    @Test
    fun chordChanges() = shell("13-chord-changes", Tab.Practice, left = 1) {
        ChordChangesScreen(
            ChordChangesUiState(chords = listOf("G", "C", "D"), bpm = 60),
            playhead = { null },
            actions = ChordChangesActions(),
            onBack = {},
        )
    }

    @Test
    fun chordChangesDrill() {
        val sr = PracticeSampleRate
        // 60 BPM, 17.4 s into the minute: practice beat 17, on D with G next.
        val head = (4 + 17.4) * sr
        val mark = StepMark(4L + 17, (4L + 17) * sr, sr.toLong(), 60)
        shell("14-chord-changes-drill", Tab.Practice, playing = true, left = 1) {
            ChordChangesScreen(
                ChordChangesUiState(chords = listOf("G", "C", "D"), drillChords = listOf("G", "C", "D"), bpm = 60, running = true),
                playhead = { PracticePlayhead(head.toLong(), mark, 4L * sr, 64L * sr, sr) },
                actions = ChordChangesActions(),
                onBack = {},
            )
        }
    }

    @Test
    fun strumming() {
        val saved = StrumGrid("1", "Campfire", 4, Subdivision.Eighth, parseStrokes("D-DU-UDU")!!, 1)
        val sr = PracticeSampleRate
        // Practice mode, bar 3, on the "&" of 2.
        val step = 8L + 16 + 3
        shell("15-strumming", Tab.Practice, playing = true, left = 1) {
            StrummingScreen(
                StrummingUiState(
                    loaded = true, saved = listOf(saved), editor = saved, source = saved, bpm = 84,
                    mode = StrumPlayMode.Practice, playingCountIn = 8,
                ),
                playhead = { PracticePlayhead(step * 17_143L, StepMark(step, step * 17_143L, 17_143L, 84), 8 * 17_143L, null, sr) },
                actions = StrummingActions(),
                onBack = {},
            )
        }
    }

    @Test
    fun permission() = snap("8-permission") { PermissionScreen(false, {}, {}) }
}
