package com.celestiallemon.tuner.practice

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import com.celestiallemon.tuner.metronome.MaxBpm
import com.celestiallemon.tuner.metronome.MinBpm
import com.celestiallemon.tuner.playalong.ChordLibrary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/** Beats of count-in before the minute starts: one bar of 4/4. */
const val ChordCountInBeats = 4

/** Length of a chord-change drill. */
const val ChordDrillSeconds = 60

/** A loop needs at least this many chords, and at least two different ones, to be practiced. */
const val MinChordChanges = 2

/** The longest loop. A chord can appear more than once, so this is slots, not distinct chords. */
const val MaxChordChanges = 16
const val DefaultChordBpm = 60

/**
 * The 1-minute chord-change drill: a one-bar count-in, then a chord change on every beat for exactly 60 seconds,
 * cycling through the chosen chords in order. The first beat of each loop is accented so you can hear where it
 * starts again.
 */
class ChordChangeScript(
    val chordCount: Int,
    private val sounds: PracticeSounds,
    sampleRate: Int = sounds.sampleRate,
    override val countInSteps: Int = ChordCountInBeats,
    seconds: Int = ChordDrillSeconds,
) : StepScript {
    override val stepsPerBeat = 1
    override val activeFrames: Long = seconds.toLong() * sampleRate

    override fun cue(step: Long): StepCue = when {
        step < countInSteps -> StepCue(listOf((if (step == 0L) sounds.countInFirst else sounds.countIn) to 1f))
        chordIndexForStep(step, countInSteps, chordCount) == 0 -> StepCue(listOf(sounds.accent to 1f))
        else -> StepCue(listOf(sounds.beat to 1f))
    }
}

/** The chord (index into the chosen list) that is played on [step], or null during the count-in. */
fun chordIndexForStep(step: Long, countInSteps: Int, chordCount: Int): Int? {
    if (step < countInSteps || chordCount <= 0) return null
    return ((step - countInSteps) % chordCount).toInt()
}

enum class DrillPhase { Ready, CountIn, Active }

/** Everything the drill screen shows at one moment, all derived from the audio playhead. */
data class ChordDrillFrame(
    val phase: DrillPhase,
    /** 1-based count-in beat (1..4) during the count-in, else 0. */
    val countInBeat: Int,
    /** Index of the chord to play now, or null before practice starts. */
    val current: Int?,
    /** Index of the chord coming up on the next beat (the first chord during the count-in). */
    val next: Int,
    /**
     * Changes heard so far, counting the current beat and the first chord. A beat that repeats the chord before it
     * isn't a change.
     */
    val changes: Long,
    /** Progress [0, 1) through the current beat, for the pulse. */
    val beatFraction: Float,
    val remainingMillis: Long,
    /** The tempo the beat on the speaker was played at. */
    val audibleBpm: Int?,
    /** The beat being heard is the last of the minute: there is no next chord, only the finish. */
    val finalBeat: Boolean = false,
)

/** Maps the speaker position to what the drill screen shows for [chords]. */
fun chordDrillFrame(
    playhead: PracticePlayhead?,
    chords: List<String>,
    countInSteps: Int = ChordCountInBeats,
    seconds: Int = ChordDrillSeconds,
): ChordDrillFrame {
    val chordCount = chords.size
    val full = seconds * 1_000L
    val mark = playhead?.mark
    if (playhead == null || mark == null) {
        return ChordDrillFrame(DrillPhase.Ready, 0, null, 0, 0, 0f, full, null)
    }
    val current = chordIndexForStep(mark.step, countInSteps, chordCount)
    return if (current == null) {
        ChordDrillFrame(
            phase = DrillPhase.CountIn,
            countInBeat = (mark.step + 1).toInt(),
            current = null,
            next = 0,
            changes = 0,
            beatFraction = playhead.fraction,
            remainingMillis = full,
            audibleBpm = mark.bpm,
        )
    } else {
        ChordDrillFrame(
            phase = DrillPhase.Active,
            countInBeat = 0,
            current = current,
            next = (current + 1) % chordCount.coerceAtLeast(1),
            changes = changesIn(chords, mark.step - countInSteps + 1),
            beatFraction = playhead.fraction,
            remainingMillis = playhead.remainingMillis ?: full,
            audibleBpm = mark.bpm,
            finalBeat = playhead.isFinalStep,
        )
    }
}

/**
 * Number of chord changes in the first [beats] beats of practice on [loop], counting the first chord. A beat that
 * repeats the chord before it (C C G G holds each chord for two beats) isn't a change, and neither is wrapping round
 * from a loop's last chord to a first chord that's the same.
 */
fun changesIn(loop: List<String>, beats: Long): Long {
    if (loop.isEmpty() || beats <= 0) return 0
    val n = loop.size
    fun changesAt(i: Int) = loop[i] != loop[(i + n - 1) % n]
    // Beat 0 always counts. Every run of n beats after it covers each place in the loop once.
    val after = beats - 1
    return 1 + (after / n) * loop.indices.count(::changesAt) + (1..(after % n).toInt()).count(::changesAt)
}

/** Whether [loop] can be practiced: at least [MinChordChanges] chords, and not all the same one. */
fun isPlayableLoop(loop: List<String>): Boolean = loop.size >= MinChordChanges && loop.distinct().size >= 2

/** Adds [chord] at the end of the loop. The same chord can go in more than once; a full loop stays as it is. */
fun appendChord(loop: List<String>, chord: String): List<String> = if (loop.size >= MaxChordChanges) loop else loop + chord

/** Takes the chord at [index] out of the loop. */
fun removeChordAt(loop: List<String>, index: Int): List<String> =
    if (index in loop.indices) loop.toMutableList().apply { removeAt(index) } else loop

/** Moves the chord at [index] one place earlier ([delta] = -1) or later (+1); at either end it stays put. */
fun moveChordAt(loop: List<String>, index: Int, delta: Int): List<String> {
    if (index !in loop.indices) return loop
    val to = (index + delta).coerceIn(0, loop.lastIndex)
    if (to == index) return loop
    return loop.toMutableList().apply { add(to, removeAt(index)) }
}

/** Quick picks for common beginner changes. */
val ChordChangePresets: List<List<String>> = listOf(
    listOf("C", "G"),
    listOf("G", "D"),
    listOf("D", "A"),
    listOf("Am", "E"),
    listOf("Em", "C"),
    listOf("G", "C", "D"),
    listOf("C", "Am", "F", "G"),
)

/**
 * A finished minute. [bpm] is the tempo it ended at; [minBpm]..[maxBpm] is the range it was played at, which differs
 * only if the tempo was changed during the minute.
 */
data class ChordDrillResult(
    val changes: Long,
    val bpm: Int,
    val chords: List<String>,
    val minBpm: Int = bpm,
    val maxBpm: Int = bpm,
) {
    val steadyTempo: Boolean get() = minBpm == maxBpm

    /** "at 70 BPM", or for a minute whose tempo changed, the range it covered and where it ended. */
    val tempoLabel: String
        get() = if (steadyTempo) "at $bpm BPM" else "at $minBpm–$maxBpm BPM, ending at $bpm"
}

data class ChordChangesUiState(
    /** The song this loop belongs to, or null for free practice with any chord. Each has its own loop and tempo. */
    val songId: String? = null,
    /** The chords a loop is built from: the song's, or for free practice (empty here) the whole chord library. */
    val palette: List<String> = emptyList(),
    val chords: List<String> = listOf("C", "G"),
    val bpm: Int = DefaultChordBpm,
    /** The chords the running (or last) drill was started with, which the stage shows. */
    val drillChords: List<String> = emptyList(),
    val running: Boolean = false,
    val result: ChordDrillResult? = null,
    val failed: Boolean = false,
    /** Id of the running (or last) drill; callbacks from any other drill are ignored. */
    val session: Long = 0L,
    /** The loop as it was before it was cleared, until anything else changes it, so a clear can be undone. */
    val cleared: List<String>? = null,
) {
    val canStart: Boolean get() = isPlayableLoop(chords)
}

/**
 * 1-minute chord changes, free or for one song ([open]). Owns its own audio stream, separate from the metronome, so it
 * never changes the metronome's tempo or anything song-linked. Each song's loop and tempo, and the free one's, are kept
 * in their own preferences file.
 */
class ChordChangesViewModel @JvmOverloads constructor(
    application: Application,
    val engine: PracticeEngine = PracticeEngine(),
    private val sounds: PracticeSounds = PracticeSounds(engine.sampleRate),
) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)

    private val sessions = AtomicLong()
    private val _state = MutableStateFlow(loadSettings())
    val state: StateFlow<ChordChangesUiState> = _state.asStateFlow()

    private fun loadSettings(
        songId: String? = null,
        palette: List<String> = emptyList(),
        defaultLoop: List<String> = listOf("C", "G"),
    ): ChordChangesUiState {
        // An empty saved loop is a loop that was cleared, and stays empty; a missing one gets the default, and so does
        // one whose chords the song no longer has (its chart changed).
        val raw = prefs.getString(chordsKey(songId), null)
        val saved = if (raw == null || raw.isEmpty()) {
            raw?.let { emptyList() }
        } else {
            raw.split('|').filter { usable(it, songId, palette) }.take(MaxChordChanges).ifEmpty { null }
        }
        // A song's first tempo is the free one, which is the closest thing to how fast you change chords now.
        val bpm = prefs.getInt(bpmKey(songId), prefs.getInt(bpmKey(null), DefaultChordBpm))
        return ChordChangesUiState(
            songId = songId,
            palette = palette,
            chords = saved ?: defaultLoop.filter { usable(it, songId, palette) }.take(MaxChordChanges),
            bpm = bpm.coerceIn(MinBpm, MaxBpm),
        )
    }

    /** Free practice takes any chord with a diagram; a song takes its own chords, diagram or not. */
    private fun usable(chord: String, songId: String?, palette: List<String>) =
        if (songId == null) ChordLibrary.find(chord) != null else chord in palette

    private fun persist(s: ChordChangesUiState) = prefs.edit {
        putString(chordsKey(s.songId), s.chords.joinToString("|"))
        putInt(bpmKey(s.songId), s.bpm)
    }

    /**
     * Switches to [songId]'s loop and tempo, or with null, to free practice. [songChords] are the song's chords, which
     * its loop is built from; a song without any is practiced with the whole chord library, like free practice, but
     * still keeps its own loop. [defaultLoop] is the loop a song starts with before it has one of its own.
     * A drill that's running stops first.
     */
    fun open(songId: String?, songChords: List<String> = emptyList(), defaultLoop: List<String> = emptyList()) {
        val palette = if (songId == null) emptyList() else songChords.ifEmpty { ChordLibrary.allNames }
        val current = _state.value
        if (current.songId == songId && current.palette == palette) {
            // Coming back to a finished drill starts at the setup, not its old summary.
            if (!current.running) dismissResult()
            return
        }
        stop()
        val fallback = defaultLoop.ifEmpty { if (songChords.isEmpty()) listOf("C", "G") else songChords.take(2) }
        _state.value = loadSettings(songId, palette, fallback).copy(session = current.session)
        // A song's first tempo comes from free practice; keep it, so changing that later doesn't move this song's.
        if (songId != null && !prefs.contains(bpmKey(songId))) prefs.edit { putInt(bpmKey(songId), _state.value.bpm) }
    }

    /** Adds [chord] at the end of the loop, even if it's already in it. */
    fun add(chord: String) = setChords(appendChord(_state.value.chords, chord))

    /** Takes the chord at [index] out of the loop. */
    fun removeAt(index: Int) = setChords(removeChordAt(_state.value.chords, index))

    /** Takes the last chord out of the loop. */
    fun removeLast() = removeAt(_state.value.chords.lastIndex)

    /** Moves the chord at [index] one place earlier (-1) or later (+1) in the loop. */
    fun move(index: Int, delta: Int) = setChords(moveChordAt(_state.value.chords, index, delta))

    /** Empties the loop so it can be built again from scratch; [undoClear] brings it back. */
    fun clear() {
        val before = _state.value.chords
        if (before.isEmpty()) return
        setChords(emptyList())
        _state.update { it.copy(cleared = before) }
    }

    fun undoClear() {
        val before = _state.value.cleared ?: return
        setChords(before)
    }

    /** Replaces the whole loop. It may be empty or not yet playable while it's being built; [start] waits for that. */
    fun setChords(chords: List<String>) {
        val s = _state.value
        val clean = chords.filter { usable(it, s.songId, s.palette) }.take(MaxChordChanges)
        _state.update { it.copy(chords = clean, result = null, cleared = null) }
        persist(_state.value)
    }

    /** Tempo for the next drill, and for the running one from its next beat. */
    fun setBpm(bpm: Int) {
        val value = bpm.coerceIn(MinBpm, MaxBpm)
        _state.update { it.copy(bpm = value) }
        if (_state.value.running) engine.bpm = value
        persist(_state.value)
    }

    fun nudge(delta: Int) = setBpm(_state.value.bpm + delta)

    fun start() {
        val s = _state.value
        if (!s.canStart) return
        val chords = s.chords
        val id = sessions.incrementAndGet()
        _state.update { it.copy(running = true, result = null, failed = false, drillChords = chords, session = id) }
        // Callbacks come from the audio thread. Each checks, in the same atomic update, that its drill is still the
        // one running, so a drill that was stopped or replaced can never overwrite a newer one.
        engine.start(
            ChordChangeScript(chords.size, sounds, engine.sampleRate),
            s.bpm,
            onFinished = { summary ->
                _state.update {
                    if (it.session != id || !it.running) it
                    else it.copy(
                        running = false,
                        result = ChordDrillResult(
                            changesIn(chords, summary.activeSteps),
                            summary.endBpm,
                            chords,
                            summary.minBpm,
                            summary.maxBpm,
                        ),
                    )
                }
            },
            onFailure = { _state.update { if (it.session != id || !it.running) it else it.copy(running = false, failed = true) } },
        )
    }

    fun stop() {
        _state.update { if (it.running) it.copy(running = false) else it }
        engine.stop()
    }

    /** Back to the picker from the summary. */
    fun dismissResult() = _state.update { it.copy(result = null, failed = false) }

    fun playhead(): PracticePlayhead? = engine.playhead()

    override fun onCleared() = stop()

    companion object {
        const val PrefsName = "chord_changes"

        /** Free practice keeps the keys it always had, so an existing loop carries over. */
        private fun chordsKey(songId: String?) = if (songId == null) "chords" else "song.$songId.chords"
        private fun bpmKey(songId: String?) = if (songId == null) "bpm" else "song.$songId.bpm"
    }
}
