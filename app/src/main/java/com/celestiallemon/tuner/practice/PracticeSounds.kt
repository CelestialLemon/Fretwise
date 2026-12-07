package com.celestiallemon.tuner.practice

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * The synthesized sounds of the standalone drills. Everything is generated once, deterministically, so the same
 * pattern always sounds the same.
 */
class PracticeSounds(val sampleRate: Int = PracticeSampleRate) {
    /** Count-in tick: a lower, rounder "wood" so it can't be mistaken for practice clicks. */
    val countIn: FloatArray by lazy { click(frequency = 880.0, gain = 0.8f, decay = 60.0) }

    /** The first count-in beat, a little higher, so you hear where the bar starts. */
    val countInFirst: FloatArray by lazy { click(frequency = 1_175.0, gain = 0.9f, decay = 60.0) }

    /** Accented click (start of a chord loop or bar). */
    val accent: FloatArray by lazy { click(frequency = 1_760.0, gain = 0.95f) }

    /** Plain click. */
    val beat: FloatArray by lazy { click(frequency = 1_100.0, gain = 0.6f) }

    /** A downstroke: all six strings, low to high, full and warm. */
    val downStroke: FloatArray by lazy { strum(down = true) }

    /** An upstroke: the top four strings, high to low, lighter and brighter. */
    val upStroke: FloatArray by lazy { strum(down = false) }

    /** A short woodblock-like tick: two inharmonic partials with a fast decay and a soft attack. */
    private fun click(frequency: Double, gain: Float, decay: Double = 95.0): FloatArray {
        val length = (sampleRate * 0.045).toInt()
        return FloatArray(length) { n ->
            val t = n.toDouble() / sampleRate
            val attack = (n / (sampleRate * 0.0008)).coerceAtMost(1.0)
            val body = sin(2 * PI * frequency * t) * exp(-t * decay) +
                0.45 * sin(2 * PI * frequency * 2.76 * t) * exp(-t * (decay * 1.7))
            (gain * attack * body / 1.45).toFloat()
        }
    }

    /**
     * A plucked-string strum (Karplus–Strong) over an open E minor voicing. A downstroke sweeps all six strings from
     * the low E with a darker pick; an upstroke catches the top four from the high e, quieter and brighter. The sweep
     * direction and the timbre make the two easy to tell apart by ear.
     */
    private fun strum(down: Boolean): FloatArray {
        val strings = doubleArrayOf(82.41, 123.47, 164.81, 196.00, 246.94, 329.63)
        val order = if (down) (0..5).toList() else listOf(5, 4, 3, 2)
        val stagger = (sampleRate * if (down) 0.007 else 0.005).roundToInt()
        val length = (sampleRate * StrumSeconds).toInt()
        val out = FloatArray(length)
        val random = Random(if (down) 11 else 23)
        order.forEachIndexed { i, s ->
            val offset = i * stagger
            val pluck = pluck(strings[s], length - offset, random, smoothing = if (down) 2 else 0, decay = if (down) 0.996 else 0.993)
            // Low strings a touch louder on a downstroke, high strings on an upstroke.
            val weight = if (down) 1.0f - s * 0.06f else 0.7f + (s - 2) * 0.08f
            for (n in pluck.indices) out[offset + n] += pluck[n] * weight
        }
        // A short fade at the end so the tail never clicks if it rings out.
        val fade = (sampleRate * 0.08).toInt()
        for (n in 0 until fade) out[length - 1 - n] *= n.toFloat() / fade
        normalize(out, if (down) 0.85f else 0.6f)
        return out
    }

    private fun pluck(frequency: Double, length: Int, random: Random, smoothing: Int, decay: Double): FloatArray {
        val period = (sampleRate / frequency).roundToInt().coerceAtLeast(2)
        val buf = FloatArray(period) { random.nextFloat() * 2f - 1f }
        // Smoothing the excitation gives a softer, rounder pick; none leaves it bright and scratchy.
        repeat(smoothing) {
            for (i in buf.indices) buf[i] = 0.5f * (buf[i] + buf[(i + 1) % period])
        }
        val out = FloatArray(length.coerceAtLeast(0))
        var idx = 0
        for (n in out.indices) {
            val next = (idx + 1) % period
            val value = buf[idx]
            out[n] = value
            buf[idx] = (decay * 0.5 * (value + buf[next])).toFloat()
            idx = next
        }
        return out
    }

    private fun normalize(samples: FloatArray, peak: Float) {
        val max = samples.maxOf { abs(it) }
        if (max <= 0f) return
        val k = peak / max
        for (i in samples.indices) samples[i] *= k
    }

    companion object {
        const val StrumSeconds = 0.9
    }
}
