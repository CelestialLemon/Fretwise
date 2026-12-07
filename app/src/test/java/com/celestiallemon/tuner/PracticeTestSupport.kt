package com.celestiallemon.tuner

import com.celestiallemon.tuner.practice.PcmSink
import com.celestiallemon.tuner.practice.SinkTimestamp
import com.celestiallemon.tuner.practice.StepRenderer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * A stand-in for the speaker, with a write cursor ([written]) separate from the playback head ([played]).
 *
 * By default every frame counts as played as soon as it is written. Options make it misbehave the ways a real device
 * can: slow writes ([writeDelayMs]), short writes ([maxFramesPerWrite]), writes that take nothing ([zeroAfterWrites]),
 * writes that block until [interrupt] ([blockAfterWrites]), a failing stream ([failAfterWrites]), a start that throws
 * ([failOnStart]), a head that stops short of the end ([stallPlayedAt]), a head that is set by the test
 * ([manualHead]), a 32-bit head that starts near its wrap ([headBase]), and presentation timestamps that trail the head
 * by an output latency ([latencyFrames]).
 */
class FakeSink(
    private val writeDelayMs: Long = 0,
    private val failAfterWrites: Int = Int.MAX_VALUE,
    private val maxFramesPerWrite: Int = Int.MAX_VALUE,
    private val zeroAfterWrites: Int = Int.MAX_VALUE,
    private val blockAfterWrites: Int = Int.MAX_VALUE,
    private val failOnStart: Boolean = false,
    private val stallPlayedAt: Long = Long.MAX_VALUE,
    private val manualHead: Boolean = false,
    private val headBase: Long = 0L,
    private val latencyFrames: Long? = null,
    /** Clock for timestamps; pass the same one to the engine. */
    private val clock: () -> Long = System::nanoTime,
    /** Keep every written sample (for comparing against the renderer). */
    private val record: Boolean = false,
    private val onRelease: () -> Unit = {},
) : PcmSink {
    val written = AtomicLong()
    private val manualPlayed = AtomicLong()
    val writes = AtomicInteger()
    @Volatile var started = false
    @Volatile var released = false
    @Volatile var interrupted = false
    @Volatile var writesAfterRelease = 0
    @Volatile var writing = false
    private val unblocked = CountDownLatch(1)
    private val recorded = ArrayList<Float>()

    /** The playback head, in frames since start. */
    var played: Long
        get() = if (manualHead) manualPlayed.get() else minOf(written.get(), stallPlayedAt)
        set(value) = manualPlayed.set(value)

    fun samples(): FloatArray = synchronized(recorded) { recorded.toFloatArray() }

    override fun start() {
        if (failOnStart) throw IllegalStateException("play() failed")
        started = true
    }

    override fun write(buffer: FloatArray, offset: Int, count: Int): Int {
        if (released) {
            writesAfterRelease++
            return -1
        }
        val n = writes.incrementAndGet()
        if (n > failAfterWrites) return -1
        if (n > zeroAfterWrites) return 0
        if (n > blockAfterWrites) {
            // Like a device whose buffer never drains: blocks until interrupted, then takes nothing.
            writing = true
            try {
                unblocked.await()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            writing = false
            return 0
        }
        if (writeDelayMs > 0) Thread.sleep(writeDelayMs)
        val take = minOf(count, maxFramesPerWrite)
        if (record) synchronized(recorded) { for (i in offset until offset + take) recorded += buffer[i] }
        written.addAndGet(take.toLong())
        return take
    }

    override fun headPosition(): Long = (headBase + played) and 0xFFFFFFFFL

    /** A timestamp the device reports as is (taken in the past), instead of one derived from [latencyFrames]. */
    @Volatile var fixedTimestamp: SinkTimestamp? = null

    override fun timestamp(): SinkTimestamp? {
        fixedTimestamp?.let { return it }
        val latency = latencyFrames ?: return null
        return SinkTimestamp((headBase + (played - latency).coerceAtLeast(0L)) and 0xFFFFFFFFL, clock())
    }

    override fun interrupt() {
        interrupted = true
        unblocked.countDown()
    }

    override fun release() {
        onRelease()
        released = true
    }
}

/** Hands out [FakeSink]s, remembers them, and tracks how many are open at once. */
class FakeSinks(private val make: () -> FakeSink = { FakeSink() }) : (Int) -> PcmSink {
    val made = CopyOnWriteArrayList<FakeSink>()
    private val open = AtomicInteger()
    val maxOpen = AtomicInteger()

    override fun invoke(sampleRate: Int): PcmSink {
        val sink = make()
        made += sink
        val now = open.incrementAndGet()
        maxOpen.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        return object : PcmSink by sink {
            override fun release() {
                sink.release()
                open.decrementAndGet()
            }
        }
    }
}

/** Renders [seconds] of a script into one buffer. */
fun StepRenderer.renderSeconds(seconds: Double): FloatArray {
    val total = (seconds * sampleRate).toInt()
    val out = FloatArray(total)
    val chunk = FloatArray(256)
    var pos = 0
    while (pos < total) {
        val n = minOf(chunk.size, total - pos)
        render(chunk, n)
        System.arraycopy(chunk, 0, out, pos, n)
        pos += n
    }
    return out
}

fun FloatArray.peak(from: Int, to: Int): Float {
    var m = 0f
    for (i in from.coerceAtLeast(0) until to.coerceAtMost(size)) m = maxOf(m, abs(this[i]))
    return m
}

/** Waits until [condition] holds, up to [timeoutMs]. */
fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return true
        Thread.sleep(5)
    }
    return condition()
}
