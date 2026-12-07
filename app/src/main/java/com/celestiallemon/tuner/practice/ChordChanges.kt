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

const val MinChordChanges = 2
const val MaxChordChanges = 8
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
    /** Changes heard so far (beats of active practice, counting the current one). */
    val changes: Long,
    /** Progress [0, 1) through the current beat, for the pulse. */
    val beatFraction: Float,
    val remainingMillis: Long,
    /** The tempo the beat on the speaker was played at. */
    val audibleBpm: Int?,
    /** The beat being heard is the last of the minute: there is no next chord, only the finish. */
    val finalBeat: Boolean = false,
)

/** Maps the speaker position to what the drill screen shows. */
fun chordDrillFrame(
    playhead: PracticePlayhead?,
    chordCount: Int,
    countInSteps: Int = ChordCountInBeats,
    seconds: Int = ChordDrillSeconds,
): ChordDrillFrame {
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
            changes = mark.step - countInSteps + 1,
            beatFraction = playhead.fraction,
            remainingMillis = playhead.remainingMillis ?: full,
            audibleBpm = mark.bpm,
            finalBeat = playhead.isFinalStep,
        )
    }
}

/** Adds or removes [chord] from an ordered selection, keeping at least [MinChordChanges] and at most [MaxChordChanges]. */
fun toggleChord(selection: List<String>, chord: String): List<String> = when {
    chord in selection -> if (selection.size > MinChordChanges) selection - chord else selection
    selection.size >= MaxChordChanges -> selection
    else -> selection + chord
}

/** Moves [chord] one place earlier ([delta] = -1) or later (+1) in the loop; at either end it stays put. */
fun moveChord(selection: List<String>, chord: String, delta: Int): List<String> {
    val from = selection.indexOf(chord)
    if (from < 0) return selection
    val to = (from + delta).coerceIn(0, selection.lastIndex)
    if (to == from) return selection
    return selection.toMutableList().apply { add(to, removeAt(from)) }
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
    val chords: List<String> = listOf("C", "G"),
    val bpm: Int = DefaultChordBpm,
    /** The chords the running (or last) drill was started with, which the stage shows. */
    val drillChords: List<String> = emptyList(),
    val running: Boolean = false,
    val result: ChordDrillResult? = null,
    val failed: Boolean = false,
    /** Id of the running (or last) drill; callbacks from any other drill are ignored. */
    val session: Long = 0L,
) {
    val canStart: Boolean get() = chords.size >= MinChordChanges
}

/**
 * Standalone 1-minute chord changes. Owns its own audio stream, separate from the metronome, so it never changes the
 * metronome's tempo or anything song-linked. The chosen chords and tempo are kept in their own preferences file.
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

    private fun loadSettings(): ChordChangesUiState {
        val saved = prefs.getString("chords", null)
            ?.split('|')
            ?.filter { ChordLibrary.find(it) != null }
            ?.distinct()
            ?.take(MaxChordChanges)
            .orEmpty()
        return ChordChangesUiState(
            chords = saved.takeIf { it.size >= MinChordChanges } ?: listOf("C", "G"),
            bpm = prefs.getInt("bpm", DefaultChordBpm).coerceIn(MinBpm, MaxBpm),
        )
    }

    private fun persist(s: ChordChangesUiState) = prefs.edit {
        putString("chords", s.chords.joinToString("|"))
        putInt("bpm", s.bpm)
    }

    fun toggle(chord: String) = setChords(toggleChord(_state.value.chords, chord))

    /** Moves [chord] one place earlier (-1) or later (+1) in the loop. */
    fun move(chord: String, delta: Int) = setChords(moveChord(_state.value.chords, chord, delta))

    fun setChords(chords: List<String>) {
        val clean = chords.filter { ChordLibrary.find(it) != null }.distinct().take(MaxChordChanges)
        if (clean.size < MinChordChanges) return
        _state.update { it.copy(chords = clean, result = null) }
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
                        result = ChordDrillResult(summary.activeSteps, summary.endBpm, chords, summary.minBpm, summary.maxBpm),
                    )
                }
            },
            onFailure = { _state.update { if (it.session != id || !it.running) it else it.copy(running = false, failed = true) } },
        )
    }

    fun stop() {
        engine.stop()
        _state.update { if (it.running) it.copy(running = false) else it }
    }

    /** Back to the picker from the summary. */
    fun dismissResult() = _state.update { it.copy(result = null, failed = false) }

    fun playhead(): PracticePlayhead? = engine.playhead()

    override fun onCleared() = engine.stop()

    companion object {
        const val PrefsName = "chord_changes"
    }
}
