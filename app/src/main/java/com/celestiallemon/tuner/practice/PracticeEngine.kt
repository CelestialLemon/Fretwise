package com.celestiallemon.tuner.practice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import kotlin.math.roundToLong

/** Sample rate of every standalone practice stream. */
const val PracticeSampleRate = 48_000

/** The number of audio frames between two grid steps at [bpm] with [stepsPerBeat] steps per beat (not rounded). */
fun framesPerStep(sampleRate: Int, bpm: Int, stepsPerBeat: Int): Double =
    sampleRate * 60.0 / (bpm.coerceAtLeast(1).toDouble() * stepsPerBeat.coerceAtLeast(1))

/** What sounds at one step of the grid. */
class StepCue(
    /** Sounds to start, each with its gain. */
    val voices: List<Pair<FloatArray, Float>> = emptyList(),
    /** Fade out whatever is still ringing before the new sounds start (a rest, or the next strum re-hitting the strings). */
    val choke: Boolean = false,
) {
    companion object {
        val Silent = StepCue()
    }
}

/**
 * What a practice stream plays. Steps are numbered from 0; the first [countInSteps] are the count-in, and the step
 * numbered [countInSteps] starts active practice. Practice then lasts [activeFrames] audio frames, or until stopped.
 */
interface StepScript {
    val stepsPerBeat: Int
    val countInSteps: Int
    val activeFrames: Long?
    fun cue(step: Long): StepCue
}

/** A step whose sound was written to the stream at [frame]. [bpm] is the tempo it was scheduled with. */
data class StepMark(val step: Long, val frame: Long, val periodFrames: Long, val bpm: Int)

/**
 * The audible position of a running stream: the frame at the speaker, the latest step that has sounded, and where
 * active practice starts and ends (in the same frames).
 */
data class PracticePlayhead(
    val headFrame: Long,
    val mark: StepMark?,
    val activeStartFrame: Long?,
    val endFrame: Long?,
    val sampleRate: Int,
) {
    /** Progress [0, 1) through the current step. */
    val fraction: Float
        get() {
            val m = mark ?: return 0f
            return ((headFrame - m.frame).toFloat() / m.periodFrames.coerceAtLeast(1L).toFloat()).coerceIn(0f, 0.999f)
        }

    /** Milliseconds of active practice left at the speaker, or null for open-ended practice. */
    val remainingMillis: Long?
        get() {
            val end = endFrame ?: return null
            val start = activeStartFrame ?: return null
            val left = (end - maxOf(headFrame, start)).coerceAtLeast(0L)
            return left * 1_000L / sampleRate
        }
}

/**
 * Turns a [StepScript] into PCM, one block at a time. Pure and single-threaded: the engine calls it from the audio
 * thread, and tests call it directly to check exactly where every sound lands.
 *
 * Steps sit on an exact grid: step n of a stretch at one tempo starts at round(anchor + n × framesPerStep), so there
 * is no rounding drift however long it plays. A tempo change takes effect from the next step: the step that is
 * already counting down keeps the old tempo, and the grid re-anchors on the step after it.
 */
class StepRenderer(
    val sampleRate: Int,
    private val script: StepScript,
    initialBpm: Int,
) {
    @Volatile var bpm: Int = initialBpm

    @Volatile var activeStartFrame: Long? = null
        private set

    @Volatile var endFrame: Long? = null
        private set

    /** Frames rendered so far. */
    var framesRendered = 0L
        private set

    /** Active (post count-in) steps that have been scheduled. */
    @Volatile var activeSteps = 0L
        private set

    private var anchorFrame = 0.0
    private var anchorStep = 0L
    private var anchorBpm = initialBpm
    private var nextStep = 0L
    private var nextStepFrame = 0L

    private val marks = ArrayDeque<StepMark>()
    private val voices = ArrayList<PlayingVoice>()

    private class PlayingVoice(val samples: FloatArray, val gain: Float) {
        var pos = 0
        var fadeLeft = -1
    }

    /** True once the stream has played to [endFrame]. */
    val finished: Boolean get() = endFrame?.let { framesRendered >= it } ?: false

    /** The latest step that started at or before [frame]. */
    fun markAt(frame: Long): StepMark? = synchronized(marks) { marks.lastOrNull { it.frame <= frame } }

    /** Every step that is still in the log (the last [LogSize]); for tests. */
    fun marks(): List<StepMark> = synchronized(marks) { marks.toList() }

    private fun exactFrame(step: Long) =
        anchorFrame + (step - anchorStep) * framesPerStep(sampleRate, anchorBpm, script.stepsPerBeat)

    /** Fills [out] with the next [count] frames. */
    fun render(out: FloatArray, count: Int = out.size) {
        for (i in 0 until count) {
            val frame = framesRendered + i
            val end = endFrame
            if (end != null && frame == end) {
                // Practice is over: cut what is still ringing with a short fade instead of a click.
                for (v in voices) if (v.fadeLeft < 0) v.fadeLeft = FadeFrames
            }
            if ((end == null || frame < end) && frame == nextStepFrame) trigger(frame)
            out[i] = mix()
        }
        framesRendered += count
    }

    private fun trigger(frame: Long) {
        val step = nextStep
        // Re-anchor on a tempo change so the new tempo applies from this step onwards, exactly.
        val live = bpm
        if (live != anchorBpm) {
            anchorFrame = exactFrame(step)
            anchorStep = step
            anchorBpm = live
        }
        if (step == script.countInSteps.toLong()) {
            activeStartFrame = frame
            endFrame = script.activeFrames?.let { frame + it }
        }
        if (step >= script.countInSteps) activeSteps++
        val following = Math.round(exactFrame(step + 1))
        synchronized(marks) {
            marks.addLast(StepMark(step, frame, (following - frame).coerceAtLeast(1L), anchorBpm))
            while (marks.size > LogSize) marks.removeFirst()
        }
        val cue = script.cue(step)
        if (cue.choke) for (v in voices) if (v.fadeLeft < 0) v.fadeLeft = FadeFrames
        for ((samples, gain) in cue.voices) {
            if (samples.isNotEmpty() && gain > 0f) voices.add(PlayingVoice(samples, gain))
        }
        nextStep = step + 1
        nextStepFrame = following
        // A step may never land in the past, even for absurd tempos.
        if (nextStepFrame <= frame) nextStepFrame = frame + 1
    }

    private fun mix(): Float {
        if (voices.isEmpty()) return 0f
        var sum = 0f
        val it = voices.iterator()
        while (it.hasNext()) {
            val v = it.next()
            var s = v.samples[v.pos++] * v.gain
            if (v.fadeLeft >= 0) {
                s *= v.fadeLeft.toFloat() / FadeFrames
                v.fadeLeft--
            }
            sum += s
            if (v.pos >= v.samples.size || v.fadeLeft == 0) it.remove()
        }
        return sum.coerceIn(-1f, 1f)
    }

    companion object {
        const val LogSize = 64
        /** 5 ms at 48 kHz. */
        const val FadeFrames = 240
    }
}

/** Where the engine's PCM goes. The real one is an [AudioTrack]; tests use a fake. */
interface PcmSink {
    /** Writes [count] frames, blocking until they fit. Returns a negative number if the stream failed. */
    fun write(buffer: FloatArray, count: Int): Int

    /** Frames that have reached the speaker, or null if unknown. */
    fun playedFrames(): Long?

    /** Waits (at most [timeoutMs]) until [frames] frames have been played. */
    fun drain(frames: Long, timeoutMs: Long)

    /** Stops output at once, dropping anything still buffered, and frees the stream. */
    fun release()
}

/** Low-latency mono float [AudioTrack] sink. */
class AudioTrackSink(sampleRate: Int) : PcmSink {
    private val track: AudioTrack = run {
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(minBuffer.coerceAtLeast(1024) * 2)
            .build()
            .also { it.play() }
    }

    override fun write(buffer: FloatArray, count: Int) = track.write(buffer, 0, count, AudioTrack.WRITE_BLOCKING)

    override fun playedFrames(): Long? = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrNull()

    override fun drain(frames: Long, timeoutMs: Long) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            val played = playedFrames() ?: return
            if (played >= frames) return
            Thread.sleep(2)
        }
    }

    override fun release() {
        runCatching { track.pause(); track.flush(); track.stop() }
        track.release()
    }
}

/**
 * Plays a [StepScript] on its own audio thread. One engine plays one stream at a time; [start] replaces whatever was
 * playing. Every session has its own flag, so a worker left over from an earlier session can never report or publish.
 */
class PracticeEngine(
    val sampleRate: Int = PracticeSampleRate,
    private val sinkFactory: (Int) -> PcmSink = ::AudioTrackSink,
) {
    private class Session(val renderer: StepRenderer) {
        @Volatile var active = true
        @Volatile var sink: PcmSink? = null
    }

    @Volatile private var session: Session? = null
    private var thread: Thread? = null

    val isRunning: Boolean get() = session?.active == true

    /** Tempo of the running stream; changes apply from the next step. */
    var bpm: Int
        get() = session?.renderer?.bpm ?: 0
        set(value) {
            session?.renderer?.bpm = value
        }

    /**
     * Starts [script] at [bpm]. [onFinished] runs (on the audio thread) once a timed script has been heard to its
     * end, with the number of active steps played; [onFailure] if the device refused or lost the stream.
     */
    fun start(script: StepScript, bpm: Int, onFinished: (Long) -> Unit = {}, onFailure: () -> Unit = {}) {
        stop()
        val current = Session(StepRenderer(sampleRate, script, bpm))
        synchronized(this) {
            session = current
            thread = Thread({ runSession(current, onFinished, onFailure) }, "practice-audio").apply { start() }
        }
    }

    /** Stops playback at once and waits briefly for the audio thread to let go of the device. */
    fun stop() {
        val worker = synchronized(this) {
            session?.active = false
            session = null
            thread.also { thread = null }
        }
        if (worker !== Thread.currentThread()) worker?.join(500)
    }

    /** Where the speaker is now, or null when nothing is playing. */
    fun playhead(): PracticePlayhead? {
        val s = session ?: return null
        val head = s.sink?.playedFrames() ?: return null
        val r = s.renderer
        return PracticePlayhead(head, r.markAt(head), r.activeStartFrame, r.endFrame, sampleRate)
    }

    private fun runSession(mine: Session, onFinished: (Long) -> Unit, onFailure: () -> Unit) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var sink: PcmSink? = null
        var completed = false
        var ok = true
        try {
            sink = sinkFactory(sampleRate)
            mine.sink = sink
            val chunk = FloatArray(ChunkFrames)
            val r = mine.renderer
            while (mine.active && !r.finished) {
                r.render(chunk)
                if (sink.write(chunk, chunk.size) < 0) {
                    ok = false
                    break
                }
            }
            if (ok && mine.active && r.finished) {
                // Let the end be heard before saying it is over.
                sink.drain(r.endFrame ?: r.framesRendered, DrainTimeoutMs)
                completed = mine.active
            }
        } catch (e: Exception) {
            ok = false
        } finally {
            mine.sink = null
            sink?.let { runCatching { it.release() } }
        }
        val live = synchronized(this) {
            val isLive = session === mine && mine.active
            if (isLive) {
                mine.active = false
                session = null
                // This thread is ending by itself; nobody needs to join it (and a callback calling stop() mustn't).
                if (thread === Thread.currentThread()) thread = null
            }
            isLive
        }
        if (!live) return
        if (completed) onFinished(mine.renderer.activeSteps) else if (!ok) onFailure()
    }

    companion object {
        const val ChunkFrames = 256
        const val DrainTimeoutMs = 1_500L
    }
}

/** Rounds a duration in seconds to frames. */
fun secondsToFrames(seconds: Double, sampleRate: Int = PracticeSampleRate): Long = (seconds * sampleRate).roundToLong()
