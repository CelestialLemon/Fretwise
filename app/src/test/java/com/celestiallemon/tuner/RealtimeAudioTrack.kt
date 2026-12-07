package com.celestiallemon.tuner

import android.media.AudioTrack
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAudioTrack
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * An [AudioTrack] that behaves like a speaker in real time, so app-level tests run the production audio code
 * (`AudioTrackSink`, the metronome) instead of a fake.
 *
 * Robolectric's own shadow doesn't accept float PCM: every float write returns 0, so the engines would just fail.
 * Here a float write is accepted into a small buffer that drains at the track's sample rate while playing, and a
 * blocking write waits for room, as on a phone. `pause()` freezes the head, `flush()` drops what is queued, and
 * `getTimestamp()` reports the head with the current time.
 *
 * The companion counts what all tracks did, so a test can check that sound really started and that every stream
 * was released.
 */
@Implements(AudioTrack::class)
class RealtimeAudioTrack : ShadowAudioTrack() {
    @RealObject lateinit var real: AudioTrack

    private val lock = Any()
    private var queued = 0L
    private var headAtMark = 0L
    private var markNanos = 0L
    private var playing = false
    private var released = false

    private val rate get() = real.sampleRate.toLong()

    /** The head, advancing in real time while playing, but never past what was written (an underrun stalls it). */
    private fun headLocked(): Long {
        if (!playing) return headAtMark
        val now = System.nanoTime()
        val h = headAtMark + (now - markNanos) * rate / 1_000_000_000L
        if (h >= queued) {
            headAtMark = queued
            markNanos = now
            return queued
        }
        return h
    }

    private fun markLocked(head: Long) {
        headAtMark = head
        markNanos = System.nanoTime()
    }

    @Implementation
    protected fun native_start() {
        synchronized(lock) {
            markLocked(headLocked())
            playing = true
            live += this
        }
    }

    @Implementation
    protected fun native_pause() {
        synchronized(lock) {
            markLocked(headLocked())
            playing = false
        }
    }

    @Implementation
    protected fun native_stop() = native_pause()

    @Implementation
    override fun flush() {
        synchronized(lock) {
            val h = headLocked()
            queued = h
            markLocked(h)
        }
    }

    @Implementation
    protected fun native_release() {
        synchronized(lock) {
            if (released) return
            released = true
            playing = false
        }
        live -= this
        releases.incrementAndGet()
    }

    @Implementation
    protected fun native_write_float(audioData: FloatArray, offsetInFloats: Int, sizeInFloats: Int, format: Int, isBlocking: Boolean): Int {
        while (true) {
            synchronized(lock) {
                if (released) return AudioTrack.ERROR_DEAD_OBJECT
                val room = BufferFrames - (queued - headLocked())
                if (room > 0) {
                    val n = minOf(sizeInFloats.toLong(), room).toInt()
                    queued += n
                    framesWritten.addAndGet(n.toLong())
                    return n
                }
                // Full and not draining (paused or stopped): a blocking write returns what it took, nothing.
                if (!playing || !isBlocking) return 0
            }
            Thread.sleep(1)
        }
    }

    @Implementation
    override fun getPlaybackHeadPosition(): Int = synchronized(lock) { headLocked().toInt() }

    @Implementation
    protected fun native_get_timestamp(longArray: LongArray): Int {
        synchronized(lock) {
            longArray[0] = headLocked()
            longArray[1] = System.nanoTime()
        }
        return AudioTrack.SUCCESS
    }

    companion object {
        /** About 85 ms at 48 kHz, like a low-latency stream with a couple of bursts queued. */
        const val BufferFrames = 4096L

        /** Tracks started and not yet released. */
        val live: MutableSet<RealtimeAudioTrack> = Collections.synchronizedSet(HashSet())
        val releases = AtomicLong()
        val framesWritten = AtomicLong()

        fun reset() {
            live.clear()
            releases.set(0)
            framesWritten.set(0)
        }

        val liveCount: Int get() = live.size
    }
}
