package com.celestiallemon.tuner.practice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sign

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
    /** What the script scheduled for this step (e.g. the stroke), carried on its [StepMark] for the screen. */
    val tag: Any? = null,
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

/**
 * A step whose sound was rendered at [frame]. [bpm] is the tempo it was scheduled with, and [tag] is what the script
 * actually scheduled for it (which can differ from what the editor shows now, if it changed after rendering).
 */
data class StepMark(val step: Long, val frame: Long, val periodFrames: Long, val bpm: Int, val tag: Any? = null)

/**
 * The audible position of a running stream: the frame being heard, the latest step that has sounded (null until
 * sound has actually started), and where active practice starts and ends (in the same frames).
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

    /** True when the sounding step is the last one: the next would land at or after the end of a timed script. */
    val isFinalStep: Boolean
        get() {
            val end = endFrame ?: return false
            val m = mark ?: return false
            return m.frame >= (activeStartFrame ?: Long.MAX_VALUE) && m.frame + m.periodFrames >= end - StepRenderer.FadeFrames
        }
}

/** Tempo and length of the active part of a finished stream. */
data class PracticeSummary(
    /** Active (post count-in) steps that sounded. */
    val activeSteps: Long,
    val startBpm: Int,
    val minBpm: Int,
    val maxBpm: Int,
    val endBpm: Int,
) {
    /** True if every active step was played at one tempo. */
    val steadyTempo: Boolean get() = minBpm == maxBpm
}

/**
 * Gently rounds off peaks above [SoftKnee] so overlapping sounds can never hard-clip: the output approaches, but never
 * reaches, [SoftCeiling]. Below the knee the signal is untouched, and the curve's slope is continuous at the knee.
 */
fun softLimit(x: Float): Float {
    val a = abs(x)
    if (a <= SoftKnee) return x
    val room = SoftCeiling - SoftKnee
    val over = a - SoftKnee
    return sign(x) * (SoftKnee + room * over / (over + room))
}

const val SoftKnee = 0.75f
const val SoftCeiling = 0.97f

/**
 * Turns a [StepScript] into PCM, one block at a time. Pure and single-threaded: the engine calls it from the audio
 * thread, and tests call it directly to check exactly where every sound lands.
 *
 * Steps sit on an exact grid: step n of a stretch at one tempo starts at round(anchor + n × framesPerStep), so there
 * is no rounding drift however long it plays. A tempo change takes effect from the next step: the step that is
 * already counting down keeps the old tempo, and the grid re-anchors on the step after it.
 *
 * A timed script fades everything out over the last [FadeFrames] before [endFrame], reaching silence exactly at it, so
 * the stream can stop on the end frame without a click. Nothing new starts inside that fade.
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
    private var startBpm = 0
    private var minBpm = Int.MAX_VALUE
    private var maxBpm = 0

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

    /** The tempo of the active steps so far. */
    fun summary(): PracticeSummary = synchronized(marks) {
        if (activeSteps == 0L) PracticeSummary(0, anchorBpm, anchorBpm, anchorBpm, anchorBpm)
        else PracticeSummary(activeSteps, startBpm, minBpm, maxBpm, anchorBpm)
    }

    private fun exactFrame(step: Long) =
        anchorFrame + (step - anchorStep) * framesPerStep(sampleRate, anchorBpm, script.stepsPerBeat)

    /** Fills [out] with the next [count] frames. */
    fun render(out: FloatArray, count: Int = out.size) {
        for (i in 0 until count) {
            val frame = framesRendered + i
            val end = endFrame
            if (end != null && frame >= end) {
                // Practice is over: the fade below has already brought everything to silence.
                voices.clear()
                out[i] = 0f
                continue
            }
            if ((end == null || frame < end - FadeFrames) && frame == nextStepFrame) trigger(frame)
            var s = softLimit(mix())
            val endNow = endFrame
            if (endNow != null && frame > endNow - FadeFrames) s *= (endNow - frame).toFloat() / FadeFrames
            out[i] = s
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
        val following = Math.round(exactFrame(step + 1))
        val cue = script.cue(step)
        synchronized(marks) {
            if (step >= script.countInSteps) {
                if (activeSteps == 0L) startBpm = anchorBpm
                minBpm = minOf(minBpm, anchorBpm)
                maxBpm = maxOf(maxBpm, anchorBpm)
                activeSteps++
            }
            marks.addLast(StepMark(step, frame, (following - frame).coerceAtLeast(1L), anchorBpm, cue.tag))
            while (marks.size > LogSize) marks.removeFirst()
        }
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
        return sum
    }

    companion object {
        const val LogSize = 64
        /** 5 ms at 48 kHz. */
        const val FadeFrames = 240
    }
}

/** A presentation timestamp: the frame at [framePosition] was heard at [nanoTime] (System.nanoTime's clock). */
data class SinkTimestamp(val framePosition: Long, val nanoTime: Long)

/**
 * Where the engine's PCM goes. The real one is an [AudioTrack]; tests use a fake. Every call but [interrupt] comes
 * from one thread at a time.
 */
interface PcmSink {
    /** Starts output. If this throws, the engine still calls [release]. */
    fun start()

    /**
     * Writes up to [count] frames from [buffer] at [offset], blocking until there is room. Returns how many frames
     * were taken (possibly fewer than [count], or 0), or a negative number if the stream failed.
     */
    fun write(buffer: FloatArray, offset: Int, count: Int): Int

    /** The raw playback head: frames consumed since start, as an unsigned 32-bit counter that wraps. Null if unknown. */
    fun headPosition(): Long?

    /** When a frame was actually heard, if the device can tell; null otherwise. */
    fun timestamp(): SinkTimestamp? = null

    /** Silences output at once and unblocks a pending [write]. Safe to call from any thread. */
    fun interrupt()

    /** Stops output, dropping anything still buffered, and frees the stream. */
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
    }

    init {
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IllegalStateException("AudioTrack not initialized")
        }
    }

    override fun start() = track.play()

    override fun write(buffer: FloatArray, offset: Int, count: Int) =
        track.write(buffer, offset, count, AudioTrack.WRITE_BLOCKING)

    override fun headPosition(): Long? = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrNull()

    override fun timestamp(): SinkTimestamp? = runCatching {
        val stamp = AudioTimestamp()
        if (track.getTimestamp(stamp)) SinkTimestamp(stamp.framePosition, stamp.nanoTime) else null
    }.getOrNull()

    override fun interrupt() {
        // Pausing wakes a blocked write; flushing drops what is queued so nothing more is heard.
        runCatching { track.pause(); track.flush() }
    }

    override fun release() {
        runCatching { track.pause(); track.flush(); track.stop() }
        track.release()
    }
}

/**
 * Maps a sink's playback position to the frame being heard. The raw head is a 32-bit counter that wraps (about every
 * 25 hours at 48 kHz), so it is unwrapped into a 64-bit count from the head at [reset]. When the device gives
 * presentation timestamps, the heard frame is extrapolated from the latest one, which accounts for output latency;
 * otherwise it is the head. The result never runs ahead of the head or of the frames written, and never goes back,
 * whatever the device reports (a route change or a flush can make its counters jump).
 */
class PresentationClock(private val sampleRate: Int) {
    private var baseRaw = 0L
    private var lastRaw = 0L
    private var head = 0L
    private var heard = 0L
    private var hasAnchor = false
    private var anchorFrame = 0L
    private var anchorNanoTime = 0L

    /** Starts counting from [rawHead], the head when the stream started. */
    fun reset(rawHead: Long?) {
        baseRaw = (rawHead ?: 0L) and Mask
        lastRaw = baseRaw
        head = 0L
        heard = 0L
        hasAnchor = false
        anchorFrame = 0L
        anchorNanoTime = 0L
    }

    /** Frames consumed since [reset], from a raw 32-bit head reading. */
    fun head(rawHead: Long): Long {
        val raw = rawHead and Mask
        val delta = (raw - lastRaw) and Mask
        // A forward step, possibly across the wrap. A "step" of more than half the range is the counter going
        // backwards (a flush or a route change): hold the position and follow on from the new value.
        if (delta < HalfRange) {
            head += delta
        } else {
            hasAnchor = false
        }
        lastRaw = raw
        return head
    }

    private fun extrapolate(frame: Long, nanoTime: Long, nowNanos: Long): Long? {
        val age = nowNanos - nanoTime
        return when {
            age in 0L..MaxAgeNanos -> {
                val q = age / NanosPerSecond
                val r = age % NanosPerSecond
                frame + q * sampleRate + (r * sampleRate) / NanosPerSecond
            }
            age in -MaxFutureNanos until 0L -> {
                val aheadNanos = -age
                val q = aheadNanos / NanosPerSecond
                val r = aheadNanos % NanosPerSecond
                val aheadFrames = q * sampleRate + (r * sampleRate + NanosPerSecond - 1L) / NanosPerSecond
                (frame - aheadFrames).coerceAtLeast(0L)
            }
            else -> null
        }
    }

    /** The frame being heard at [nowNanos], or null if the position is unknown. */
    fun heard(rawHead: Long?, timestamp: SinkTimestamp?, nowNanos: Long, submitted: Long): Long? {
        if (rawHead == null) return null
        val raw = rawHead and Mask
        val unwrappedHead = head(raw)
        val consumed = unwrappedHead.coerceAtMost(submitted)
        val maxLatencyFrames = MaxLatencySeconds * sampleRate
        var estimate = consumed
        if (timestamp != null) {
            // AudioTimestamp.framePosition wraps at 32 bits on the same counter timeline as playbackHeadPosition.
            val tsRaw = timestamp.framePosition and Mask
            val at = unwrappedHead + (tsRaw - raw).toInt().toLong()
            val age = nowNanos - timestamp.nanoTime
            val validRange = if (age >= 0L) at in 0L..consumed else at in 0L..submitted
            val extrapolated = if (validRange) extrapolate(at, timestamp.nanoTime, nowNanos) else null
            if (extrapolated != null && (age >= 0L || extrapolated <= consumed) && consumed - extrapolated <= maxLatencyFrames) {
                hasAnchor = true
                anchorFrame = at
                anchorNanoTime = timestamp.nanoTime
                estimate = extrapolated.coerceIn(0L, consumed)
            } else {
                hasAnchor = false
            }
        } else if (hasAnchor) {
            val extrapolated = extrapolate(anchorFrame, anchorNanoTime, nowNanos)
            if (extrapolated != null && consumed - extrapolated <= maxLatencyFrames) {
                estimate = extrapolated.coerceIn(0L, consumed)
            } else {
                hasAnchor = false
            }
        }
        if (estimate > heard) heard = estimate
        return heard
    }

    companion object {
        private const val Mask = 0xFFFFFFFFL
        private const val HalfRange = 0x80000000L
        private const val NanosPerSecond = 1_000_000_000L
        /** A timestamp older than this is not trusted to extrapolate from. */
        const val MaxAgeNanos = 2_000_000_000L
        /** A future presentation timestamp further ahead than this is not trusted. */
        const val MaxFutureNanos = 2_000_000_000L
        /** A timestamp lagging further behind the head than this indicates a route/reset discontinuity. */
        const val MaxLatencySeconds = 2L
    }
}

/**
 * Plays a [StepScript] on its own audio thread. One engine plays one stream at a time; [start] replaces whatever was
 * playing.
 *
 * - Every session has a monotonic id. The session claims callback delivery and clears engine state under the engine
 *   lock, then invokes the callback after releasing the lock so a slow or blocked callback can never stall [stop] or
 *   [start].
 * - [stop] triggers [PcmSink.interrupt] asynchronously and waits within a single [StopJoinMs] budget for the worker
 *   and interrupt to finish, so the caller is never blocked indefinitely even if [PcmSink.interrupt] stalls behind
 *   [PcmSink.release]. Writes and the final drain check for cancellation between every block.
 * - Only one sink is ever open: a new session's worker waits for the previous one to release its sink before opening
 *   its own, so two streams can never overlap.
 * - Partial writes are retried until the whole block is taken; a stream that stops taking frames, fails, or never
 *   plays its end is reported as a failure, never as completion.
 */
open class PracticeEngine(
    val sampleRate: Int = PracticeSampleRate,
    private val sinkFactory: (Int) -> PcmSink = ::AudioTrackSink,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    private inner class Session(val id: Long, val renderer: StepRenderer) {
        private val stateLock = Any()
        @Volatile var active = true
        @Volatile var submitted = 0L
        @Volatile private var sink: PcmSink? = null
        @Volatile private var clockReady = false
        private var interruptDispatched = false
        private val clock = PresentationClock(sampleRate)

        /** Marks this session inactive without invoking any sink operation. */
        fun markCancelled() {
            synchronized(stateLock) {
                active = false
            }
        }

        fun startWith(s: PcmSink): Boolean {
            synchronized(stateLock) {
                if (!active) return false
                sink = s
            }
            if (!active) return false
            s.start()
            if (!active) return false
            synchronized(clock) {
                if (!active || sink !== s) return false
                clock.reset(s.headPosition())
                clockReady = true
            }
            return active
        }

        /**
         * Marks this session inactive and schedules [PcmSink.interrupt] asynchronously on [executor] when a sink is
         * attached, so a stalled [PcmSink.interrupt] (e.g. blocked behind [PcmSink.release]) can never hold the caller.
         */
        fun cancelAsync(executor: Executor): CountDownLatch? {
            val s = synchronized(stateLock) {
                active = false
                if (interruptDispatched) return null
                val current = sink ?: return null
                interruptDispatched = true
                current
            }
            val done = CountDownLatch(1)
            executor.execute {
                try {
                    val stillAttached = synchronized(stateLock) { sink === s }
                    if (stillAttached) {
                        runCatching { s.interrupt() }
                    }
                } finally {
                    done.countDown()
                }
            }
            return done
        }

        fun detachAndRelease(s: PcmSink) {
            synchronized(stateLock) {
                if (sink === s) sink = null
            }
            runCatching { s.release() }
        }

        fun heardFrame(): Long? {
            if (!active || !clockReady) return null
            // Serialize sink position sampling with clock updates so concurrent callers (UI playhead polling and
            // worker drain) can never apply older samples after newer ones and double-count wrapped deltas.
            // stop()/cancelAsync()/detachAndRelease() never acquire this lock.
            return synchronized(clock) {
                val s = synchronized(stateLock) {
                    if (!active || !clockReady) null else sink
                } ?: return null
                val rawHead = runCatching { s.headPosition() }.getOrNull()
                val ts = runCatching { s.timestamp() }.getOrNull()
                val now = nanoClock()
                val sub = submitted
                if (!active || sink !== s) null
                else clock.heard(rawHead, ts, now, sub)
            }
        }
    }

    private enum class Outcome { Completed, Cancelled, Failed }

    private val lock = Any()
    @Volatile private var session: Session? = null
    private var thread: Thread? = null
    private var lastId = 0L
    private val sinkGate = Semaphore(1)
    private val openSinks = AtomicInteger()

    val isRunning: Boolean get() = session?.active == true

    /** Id of the running session, or null. */
    val sessionId: Long? get() = session?.takeIf { it.active }?.id

    /** Sinks that are open right now (at most one); for tests. */
    val openStreams: Int get() = openSinks.get()

    /** Frames the running session's sink has taken; for tests. */
    val submittedFrames: Long get() = session?.submitted ?: 0L

    /** Tempo of the running stream; changes apply from the next step. */
    var bpm: Int
        get() = session?.renderer?.bpm ?: 0
        set(value) {
            session?.renderer?.bpm = value
        }

    /**
     * Starts [script] at [bpm] and returns the new session's id. [onFinished] runs (on the audio thread) once a timed
     * script has been heard to its end; [onFailure] if the device refused or lost the stream. Neither runs if the
     * session is stopped or replaced first.
     */
    open fun start(
        script: StepScript,
        bpm: Int,
        onFinished: (PracticeSummary) -> Unit = {},
        onFailure: () -> Unit = {},
    ): Long {
        val prevSession: Session?
        val prevWorker: Thread?
        val id: Long
        synchronized(lock) {
            prevSession = session
            prevWorker = thread
            prevSession?.markCancelled()
            val current = Session(++lastId, StepRenderer(sampleRate, script, bpm))
            val worker = Thread({ runSession(current, onFinished, onFailure) }, "practice-audio-${current.id}").apply {
                isDaemon = true
            }
            session = current
            thread = worker
            worker.start()
            id = current.id
        }
        finishStop(prevSession, prevWorker)
        return id
    }

    /** Silences playback at once, then waits within [StopJoinMs] for the audio thread to release the device. */
    open fun stop() {
        val (stopped, worker) = synchronized(lock) {
            val s = session
            val w = thread
            s?.markCancelled()
            session = null
            thread = null
            s to w
        }
        finishStop(stopped, worker)
    }

    private fun finishStop(stopped: Session?, worker: Thread?) {
        if (stopped == null && worker == null) return
        val deadlineNanos = System.nanoTime() + StopJoinMs * 1_000_000L
        val interruptDone = stopped?.cancelAsync(interruptExecutor)
        if (worker != null && worker !== Thread.currentThread()) {
            val remainingMs = ((deadlineNanos - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
            if (remainingMs > 0L) {
                try {
                    worker.join(remainingMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        if (interruptDone != null) {
            val remainingNanos = (deadlineNanos - System.nanoTime()).coerceAtLeast(0L)
            if (remainingNanos > 0L) {
                try {
                    interruptDone.await(remainingNanos, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    /** What is being heard now, or null when nothing is playing. The mark stays null until sound has started. */
    open fun playhead(): PracticePlayhead? {
        val s = session ?: return null
        if (!s.active) return null
        val heard = s.heardFrame() ?: return null
        val r = s.renderer
        val mark = if (heard > 0L) r.markAt(heard) else null
        return PracticePlayhead(heard, mark, r.activeStartFrame, r.endFrame, sampleRate)
    }

    private fun acquireSinkGate(mine: Session): Boolean {
        val deadline = System.nanoTime() + GateTimeoutMs * 1_000_000
        while (mine.active) {
            val leftMs = ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(0L)
            if (leftMs == 0L) return false
            val acquired = try {
                sinkGate.tryAcquire(minOf(leftMs, GatePollMs), TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                return false
            }
            if (acquired) return true
        }
        return false
    }

    private fun runSession(mine: Session, onFinished: (PracticeSummary) -> Unit, onFailure: () -> Unit) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val gate = acquireSinkGate(mine)
        val outcome = if (!gate) {
            if (mine.active) Outcome.Failed else Outcome.Cancelled
        } else {
            try {
                play(mine)
            } finally {
                sinkGate.release()
            }
        }
        val deliverOutcome: Outcome
        val summary: PracticeSummary?
        synchronized(lock) {
            if (session !== mine || !mine.active) return
            mine.markCancelled()
            session = null
            // This thread is ending by itself; nobody needs to join it (and a callback calling stop() mustn't).
            if (thread === Thread.currentThread()) thread = null
            deliverOutcome = outcome
            summary = if (outcome == Outcome.Completed) mine.renderer.summary() else null
        }
        when (deliverOutcome) {
            Outcome.Completed -> onFinished(summary!!)
            Outcome.Failed -> onFailure()
            Outcome.Cancelled -> Unit
        }
    }

    private fun play(mine: Session): Outcome {
        if (!mine.active) return Outcome.Cancelled
        var sink: PcmSink? = null
        try {
            sink = sinkFactory(sampleRate)
            openSinks.incrementAndGet()
            if (!mine.startWith(sink)) return Outcome.Cancelled
            val chunk = FloatArray(ChunkFrames)
            val r = mine.renderer
            while (!r.finished) {
                if (!mine.active) return Outcome.Cancelled
                r.render(chunk)
                val written = writeFully(mine, sink, chunk)
                if (written != Outcome.Completed) return written
            }
            // Let the end be heard before saying it is over.
            return drain(mine, r.endFrame ?: r.framesRendered)
        } catch (e: Exception) {
            return if (mine.active) Outcome.Failed else Outcome.Cancelled
        } finally {
            if (sink != null) {
                mine.detachAndRelease(sink)
                openSinks.decrementAndGet()
            }
        }
    }

    /** Writes the whole of [chunk], retrying the part a short write left over. */
    private fun writeFully(mine: Session, sink: PcmSink, chunk: FloatArray): Outcome {
        var offset = 0
        var idle = 0
        while (offset < chunk.size) {
            if (!mine.active) return Outcome.Cancelled
            val n = sink.write(chunk, offset, chunk.size - offset)
            when {
                n < 0 -> return if (mine.active) Outcome.Failed else Outcome.Cancelled
                n == 0 -> {
                    if (!mine.active) return Outcome.Cancelled
                    if (++idle > MaxIdleWrites) return Outcome.Failed
                    Thread.sleep(IdleWriteSleepMs)
                }
                else -> {
                    val taken = minOf(n, chunk.size - offset)
                    offset += taken
                    mine.submitted += taken
                    idle = 0
                }
            }
        }
        return Outcome.Completed
    }

    /** Waits until [endFrame] has been heard; a stream that doesn't get there in time has failed. */
    private fun drain(mine: Session, endFrame: Long): Outcome {
        val deadline = System.nanoTime() + DrainTimeoutMs * 1_000_000
        while (true) {
            if (!mine.active) return Outcome.Cancelled
            val heard = mine.heardFrame() ?: return if (mine.active) Outcome.Failed else Outcome.Cancelled
            if (heard >= endFrame) return Outcome.Completed
            if (System.nanoTime() > deadline) return Outcome.Failed
            Thread.sleep(2)
        }
    }

    companion object {
        const val ChunkFrames = 256
        const val DrainTimeoutMs = 1_500L
        const val StopJoinMs = 500L
        /** How long a new session waits for the previous one to let go of the device. */
        const val GateTimeoutMs = 3_000L
        private const val GatePollMs = 10L
        /** Consecutive writes that take nothing before the stream counts as stuck (about 0.4 s). */
        const val MaxIdleWrites = 200
        const val IdleWriteSleepMs = 2L
        private const val InterruptKeepAliveSeconds = 1L
        private val interruptThreadId = AtomicInteger()
        private val interruptExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
            0,
            Int.MAX_VALUE,
            InterruptKeepAliveSeconds,
            TimeUnit.SECONDS,
            SynchronousQueue(),
        ) { runnable ->
            Thread(runnable, "practice-interrupt-${interruptThreadId.incrementAndGet()}").apply {
                isDaemon = true
            }
        }
    }
}

/** Rounds a duration in seconds to frames. */
fun secondsToFrames(seconds: Double, sampleRate: Int = PracticeSampleRate): Long = (seconds * sampleRate).roundToLong()
