package com.celestiallemon.tuner.practice

import com.celestiallemon.tuner.playalong.StrumDir

/** How finely a beat is split. Eighths give "1 & 2 &", sixteenths "1 e & a". */
enum class Subdivision(val stepsPerBeat: Int, val label: String) {
    Eighth(2, "8ths"),
    Sixteenth(4, "16ths");

    /** The count syllable for a step inside a beat. */
    fun syllable(stepInBeat: Int, beat: Int): String = when (this) {
        Eighth -> if (stepInBeat == 0) "$beat" else "&"
        Sixteenth -> when (stepInBeat) {
            0 -> "$beat"
            1 -> "e"
            2 -> "&"
            else -> "a"
        }
    }
}

val BarLengths = listOf(2, 3, 4)

/**
 * A strumming pattern for one bar: a stroke (down, up or rest) for every step of a [beats]-beat bar split by
 * [subdivision]. User patterns have an [id]; starter patterns have ids that start with "starter:".
 */
data class StrumGrid(
    val id: String? = null,
    val name: String = "",
    val beats: Int = 4,
    val subdivision: Subdivision = Subdivision.Eighth,
    val strokes: List<StrumDir> = List(beats * subdivision.stepsPerBeat) { StrumDir.Rest },
    val updatedAt: Long = 0L,
) {
    init {
        require(beats >= 1) { "beats must be positive" }
        require(strokes.size == beats * subdivision.stepsPerBeat) { "expected ${beats * subdivision.stepsPerBeat} strokes, got ${strokes.size}" }
    }

    val stepCount: Int get() = strokes.size
    val stepsPerBeat: Int get() = subdivision.stepsPerBeat
    val isStarter: Boolean get() = id?.startsWith(StarterPrefix) == true
    val isSilent: Boolean get() = strokes.all { it == StrumDir.Rest }

    fun isOnBeat(step: Int) = step % stepsPerBeat == 0
    fun label(step: Int) = subdivision.syllable(step % stepsPerBeat, step / stepsPerBeat + 1)

    /** Same strokes, ignoring identity, name and time: for "has this been edited". */
    fun sameRhythm(other: StrumGrid) = beats == other.beats && subdivision == other.subdivision && strokes == other.strokes

    /** Compact text form used in storage: D, U and - per step. */
    fun strokeCode(): String = strokes.joinToString("") { it.code.toString() }

    companion object {
        const val StarterPrefix = "starter:"
    }
}

val StrumDir.code: Char
    get() = when (this) {
        StrumDir.Down -> 'D'
        StrumDir.Up -> 'U'
        StrumDir.Rest -> '-'
    }

fun strumDirOf(code: Char): StrumDir? = when (code) {
    'D', 'd' -> StrumDir.Down
    'U', 'u' -> StrumDir.Up
    '-', '.', 'x', 'X' -> StrumDir.Rest
    else -> null
}

/** Parses "D-DU-UDU" into strokes, or null if any character isn't a stroke. */
fun parseStrokes(code: String): List<StrumDir>? = code.map { strumDirOf(it) ?: return null }

/**
 * The stroke a strumming hand that never stops moving plays on [step]: down on the beats and "&"s, up on the slots
 * between them ("&" in 8ths; "e" and "a" in 16ths).
 */
fun StrumGrid.naturalStroke(step: Int): StrumDir = if (step % 2 == 0) StrumDir.Down else StrumDir.Up

/** One tap on a slot: rest → its natural stroke → the other stroke → rest. */
fun StrumGrid.cycle(step: Int): StrumGrid {
    if (step !in strokes.indices) return this
    val natural = naturalStroke(step)
    val other = if (natural == StrumDir.Down) StrumDir.Up else StrumDir.Down
    val next = when (strokes[step]) {
        StrumDir.Rest -> natural
        natural -> other
        else -> StrumDir.Rest
    }
    return copy(strokes = strokes.toMutableList().also { it[step] = next })
}

/** Changes the subdivision, keeping every stroke that still has a slot (8ths→16ths keeps all of them). */
fun StrumGrid.withSubdivision(next: Subdivision): StrumGrid {
    if (next == subdivision) return this
    val strokes = List(beats * next.stepsPerBeat) { step ->
        val beat = step / next.stepsPerBeat
        val within = step % next.stepsPerBeat
        // Position of this step in beats, mapped back onto the old grid if it lands exactly on an old slot.
        val num = within * subdivision.stepsPerBeat
        if (num % next.stepsPerBeat != 0) StrumDir.Rest
        else strokes[beat * subdivision.stepsPerBeat + num / next.stepsPerBeat]
    }
    return copy(subdivision = next, strokes = strokes)
}

/** Changes the bar length, cutting off or adding rests at the end. */
fun StrumGrid.withBeats(next: Int): StrumGrid {
    val beatsNext = next.coerceIn(1, 8)
    if (beatsNext == beats) return this
    val size = beatsNext * stepsPerBeat
    return copy(beats = beatsNext, strokes = List(size) { strokes.getOrElse(it) { StrumDir.Rest } })
}

fun StrumGrid.cleared(): StrumGrid = copy(strokes = List(stepCount) { StrumDir.Rest })

/** Every slot strummed, down and up alternating as the hand moves. */
fun StrumGrid.alternating(): StrumGrid = copy(strokes = List(stepCount) { naturalStroke(it) })

private fun starter(key: String, name: String, beats: Int, code: String, sub: Subdivision = Subdivision.Eighth) =
    StrumGrid("${StrumGrid.StarterPrefix}$key", name, beats, sub, parseStrokes(code)!!)

/** Read-only starting points. Open one, change it, and save it as your own. */
val StarterPatterns: List<StrumGrid> = listOf(
    starter("folk", "Folk (D DU UDU)", 4, "D-DU-UDU"),
    starter("eighths", "Driving 8ths", 4, "DUDUDUDU"),
    starter("quarters", "Quarter downs", 4, "D-D-D-D-"),
    starter("ballad", "Ballad (D D DU)", 4, "D-D-D-DU"),
    starter("waltz", "Waltz 3/4", 3, "D-DUDU"),
    starter("sixteenths", "Funky 16ths", 4, "D-DU-UDU--DU-UDU", Subdivision.Sixteenth),
)

/** The default new pattern: the folk strum everyone starts with. */
fun newStrumGrid(): StrumGrid = StarterPatterns.first().copy(id = null, name = "")

/** A name for a pattern saved without typing one: "Pattern 1", "Pattern 2", … skipping names in use. */
fun defaultPatternName(existing: Collection<String>): String {
    var n = existing.size + 1
    val taken = existing.map { it.trim().lowercase() }.toSet()
    while ("pattern $n" in taken) n++
    return "Pattern $n"
}

/**
 * Plays a pattern on a loop. With [countIn], one bar of clicks comes first (practice mode). The click marks every
 * beat and accents the bar; the strums are the guide you play along to. The pattern's strokes and the mix can change
 * while it plays (read on every step); its bar length and subdivision are fixed for the life of the script.
 */
class StrumScript(
    private val live: StrumLive,
    private val sounds: PracticeSounds,
    countIn: Boolean,
) : StepScript {
    private val shape = live.grid
    override val stepsPerBeat = shape.stepsPerBeat
    override val countInSteps = if (countIn) shape.stepCount else 0
    override val activeFrames: Long? = null

    override fun cue(step: Long): StepCue {
        if (step < countInSteps) {
            val s = step.toInt()
            if (!shape.isOnBeat(s)) return StepCue.Silent
            return StepCue(listOf((if (s == 0) sounds.countInFirst else sounds.countIn) to 1f))
        }
        val grid = live.grid.takeIf { it.stepCount == shape.stepCount && it.stepsPerBeat == shape.stepsPerBeat } ?: shape
        val slot = strumSlotForStep(step, countInSteps, grid.stepCount)!!
        val voices = ArrayList<Pair<FloatArray, Float>>(2)
        if (live.click && grid.isOnBeat(slot)) voices += (if (slot == 0) sounds.accent else sounds.beat) to ClickGain
        val stroke = grid.strokes[slot]
        val strumGain = if (live.strums) live.strumGain else 0f
        when (stroke) {
            StrumDir.Down -> if (strumGain > 0f) voices += sounds.downStroke to strumGain
            StrumDir.Up -> if (strumGain > 0f) voices += sounds.upStroke to strumGain
            StrumDir.Rest -> Unit
        }
        // A new stroke re-hits the strings and a rest mutes them, so the rest is heard as silence. The stroke rides
        // on the step's mark, so the screen can show what was actually queued even if the slot is edited after.
        return StepCue(voices, choke = stroke == StrumDir.Rest || strumGain > 0f, tag = stroke)
    }

    companion object {
        const val ClickGain = 0.55f
    }
}

/** What the strum player plays, read by the audio thread on every step, so edits and switches apply at once. */
class StrumLive(grid: StrumGrid, click: Boolean, strums: Boolean, strumGain: Float) {
    @Volatile var grid = grid
    @Volatile var click = click
    @Volatile var strums = strums
    @Volatile var strumGain = strumGain
}

/** The slot of the pattern that sounds on [step], or null during the count-in. */
fun strumSlotForStep(step: Long, countInSteps: Int, stepCount: Int): Int? {
    if (step < countInSteps || stepCount <= 0) return null
    return ((step - countInSteps) % stepCount).toInt()
}

/** What the strum player shows now, from the audio playhead. */
data class StrumFrame(
    /** The slot sounding now, or null during the count-in and before the first step. */
    val slot: Int?,
    /** 1-based count-in beat, or 0. */
    val countInBeat: Int,
    /** Bars completed, counting the current one from 1. */
    val bar: Long,
    val audibleBpm: Int?,
    /** The stroke that was queued for [slot] and is sounding now (it may differ from the editor right after an edit). */
    val stroke: StrumDir? = null,
)

fun strumFrame(playhead: PracticePlayhead?, grid: StrumGrid, countInSteps: Int): StrumFrame {
    val mark = playhead?.mark ?: return StrumFrame(null, 0, 0, null)
    val slot = strumSlotForStep(mark.step, countInSteps, grid.stepCount)
    return if (slot == null) {
        StrumFrame(null, (mark.step / grid.stepsPerBeat + 1).toInt(), 0, mark.bpm)
    } else {
        StrumFrame(slot, 0, (mark.step - countInSteps) / grid.stepCount + 1, mark.bpm, mark.tag as? StrumDir)
    }
}
