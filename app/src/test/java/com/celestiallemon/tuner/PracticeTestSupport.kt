package com.celestiallemon.tuner

import com.celestiallemon.tuner.practice.PcmSink
import com.celestiallemon.tuner.practice.StepRenderer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * A stand-in for the speaker. Frames count as played as soon as they're written; [writeDelayMs] makes each write take
 * a while, like a real blocking stream; [failAfterWrites] makes the stream fail.
 */
class FakeSink(
    private val writeDelayMs: Long = 0,
    private val failAfterWrites: Int = Int.MAX_VALUE,
) : PcmSink {
    val frames = AtomicLong()
    val writes = AtomicInteger()
    @Volatile var released = false
    @Volatile var writesAfterRelease = 0

    override fun write(buffer: FloatArray, count: Int): Int {
        if (released) {
            writesAfterRelease++
            return -1
        }
        if (writes.incrementAndGet() > failAfterWrites) return -1
        if (writeDelayMs > 0) Thread.sleep(writeDelayMs)
        frames.addAndGet(count.toLong())
        return count
    }

    override fun playedFrames(): Long = frames.get()
    override fun drain(frames: Long, timeoutMs: Long) {}
    override fun release() {
        released = true
    }
}

/** Hands out [FakeSink]s and remembers them. */
class FakeSinks(private val make: () -> FakeSink = { FakeSink() }) : (Int) -> PcmSink {
    val made = CopyOnWriteArrayList<FakeSink>()
    override fun invoke(sampleRate: Int): PcmSink = make().also { made += it }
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
