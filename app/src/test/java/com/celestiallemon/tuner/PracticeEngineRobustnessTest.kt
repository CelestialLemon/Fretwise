package com.celestiallemon.tuner

import com.celestiallemon.tuner.playalong.StrumDir
import com.celestiallemon.tuner.practice.ChordChangeScript
import com.celestiallemon.tuner.practice.ChordDrillResult
import com.celestiallemon.tuner.practice.DrillPhase
import com.celestiallemon.tuner.practice.ListenStrumGain
import com.celestiallemon.tuner.practice.PracticeEngine
import com.celestiallemon.tuner.practice.PracticePlayhead
import com.celestiallemon.tuner.practice.PracticeSampleRate
import com.celestiallemon.tuner.practice.PracticeSounds
import com.celestiallemon.tuner.practice.PracticeSummary
import com.celestiallemon.tuner.practice.PresentationClock
import com.celestiallemon.tuner.practice.SinkTimestamp
import com.celestiallemon.tuner.practice.SoftCeiling
import com.celestiallemon.tuner.practice.StepCue
import com.celestiallemon.tuner.practice.StepRenderer
import com.celestiallemon.tuner.practice.StepScript
import com.celestiallemon.tuner.practice.StrumGrid
import com.celestiallemon.tuner.practice.StrumLive
import com.celestiallemon.tuner.practice.StrumScript
import com.celestiallemon.tuner.practice.Subdivision
import com.celestiallemon.tuner.practice.chordDrillFrame
import com.celestiallemon.tuner.practice.moveChord
import com.celestiallemon.tuner.practice.parseStrokes
import com.celestiallemon.tuner.practice.softLimit
import com.celestiallemon.tuner.practice.strumFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * The practice engine against a misbehaving device, and the review's regressions: stopping and restarting while the
 * device is stuck, short and empty writes, a drain that never ends, a start that throws, what the screen is told is
 * being heard, the end of the minute, and headroom.
 */
class PracticeEngineRobustnessTest {
    private val sr = PracticeSampleRate
    private val sounds = PracticeSounds(sr)

    /** An open-ended click on every step. */
    private fun loop(stepsPerBeat: Int = 1) = object : StepScript {
        override val stepsPerBeat = stepsPerBeat
        override val countInSteps = 0
        override val activeFrames: Long? = null
        override fun cue(step: Long) = StepCue(listOf(sounds.beat to 1f))
    }

    private class Calls {
        val finished = AtomicInteger()
        val failed = AtomicInteger()
        val summary = AtomicReference<PracticeSummary>()
        val done = CountDownLatch(1)
        val onFinished: (PracticeSummary) -> Unit = {
            summary.set(it)
            finished.incrementAndGet()
            done.countDown()
        }
        val onFailure: () -> Unit = {
            failed.incrementAndGet()
            done.countDown()
        }
    }

    // ---- #2 Stop and restart while the device is stuck ------------------------------------------------------------

    @Test
    fun stopDuringABlockedWriteSilencesAndReleasesAtOnce() {
        val sinks = FakeSinks { FakeSink(blockAfterWrites = 3) }
        val engine = PracticeEngine(sr, sinks)
        val calls = Calls()
        engine.start(loop(), 60, calls.onFinished, calls.onFailure)
        assertTrue(waitUntil { sinks.made.singleOrNull()?.writing == true })
        val t0 = System.nanoTime()
        engine.stop()
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        val sink = sinks.made.single()
        assertTrue("stop took $tookMs ms", tookMs < 300)
        assertTrue("the blocked write was interrupted", sink.interrupted)
        assertTrue("released before stop returned", sink.released)
        assertEquals(0, engine.openStreams)
        assertFalse(engine.isRunning)
        Thread.sleep(50)
        assertEquals(0, calls.finished.get() + calls.failed.get())
    }

    @Test
    fun stopDuringAStalledDrainReleasesAndNeverReports() {
        // The whole 1-second drill is written, but the head stops short of its end.
        val sinks = FakeSinks { FakeSink(stallPlayedAt = sr.toLong()) }
        val engine = PracticeEngine(sr, sinks)
        val calls = Calls()
        engine.start(ChordChangeScript(2, sounds, sr, seconds = 1), 240, calls.onFinished, calls.onFailure)
        // The stream is opened on the audio thread, so it may not exist yet.
        assertTrue(waitUntil { (sinks.made.singleOrNull()?.written?.get() ?: 0L) >= 2L * sr })
        Thread.sleep(50) // in the drain now
        assertFalse(sinks.made.single().released)
        val t0 = System.nanoTime()
        engine.stop()
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 300)
        assertTrue(sinks.made.single().released)
        assertEquals(0, engine.openStreams)
        Thread.sleep(PracticeEngine.DrainTimeoutMs + 200)
        assertEquals("a stopped drill never reports", 0, calls.finished.get() + calls.failed.get())
    }

    @Test
    fun restartingWhileTheOldStreamIsStillReleasingNeverOverlaps() {
        val slowRelease = AtomicInteger()
        val sinks = FakeSinks {
            // The first stream takes longer to let go than stop() waits for.
            if (slowRelease.getAndIncrement() == 0) FakeSink(blockAfterWrites = 2, onRelease = { Thread.sleep(800) })
            else FakeSink(writeDelayMs = 2)
        }
        val engine = PracticeEngine(sr, sinks)
        val first = Calls()
        val firstId = engine.start(loop(), 60, first.onFinished, first.onFailure)
        assertTrue(waitUntil { sinks.made.firstOrNull()?.writing == true })
        val second = Calls()
        val secondId = engine.start(ChordChangeScript(2, sounds, sr, seconds = 1), 240, second.onFinished, second.onFailure)
        assertTrue(secondId > firstId)
        assertEquals(secondId, engine.sessionId)
        // The new stream opens only after the old one is released.
        assertTrue(waitUntil { sinks.made.size == 2 })
        assertTrue(sinks.made[0].released)
        assertEquals("never two streams at once", 1, sinks.maxOpen.get())
        // The new drill plays to its end and reports once; the old one never reports.
        assertTrue(second.done.await(10, TimeUnit.SECONDS))
        assertEquals(1, second.finished.get())
        assertEquals(0, first.finished.get() + first.failed.get())
        assertTrue(waitUntil { engine.openStreams == 0 })
    }

    @Test
    fun aStoppedSessionsCompletionIsNeverDelivered() {
        // The old session finishes rendering and is waiting for its end to be heard when a new one starts.
        val sinks = FakeSinks { FakeSink(manualHead = true) }
        val engine = PracticeEngine(sr, sinks)
        val first = Calls()
        engine.start(ChordChangeScript(2, sounds, sr, seconds = 1), 240, first.onFinished, first.onFailure)
        val old = sinks.made.let { m -> assertTrue(waitUntil { m.isNotEmpty() && m[0].written.get() >= 2L * sr }); m[0] }
        engine.start(loop(), 60)
        old.played = 10L * sr // the device now says the end was heard: too late, the session is gone
        Thread.sleep(100)
        assertEquals(0, first.finished.get() + first.failed.get())
        assertTrue(engine.isRunning)
        engine.stop()
    }

    // ---- #3 Short and empty writes, drain failure, start failure ---------------------------------------------------

    @Test
    fun shortWritesAreRetriedSoTheTimelineStaysExact() {
        // A device that takes at most half a block per write.
        val sinks = FakeSinks { FakeSink(maxFramesPerWrite = PracticeEngine.ChunkFrames / 2, record = true) }
        val engine = PracticeEngine(sr, sinks)
        val calls = Calls()
        engine.start(ChordChangeScript(2, sounds, sr, seconds = 1), 240, calls.onFinished, calls.onFailure)
        assertTrue(calls.done.await(10, TimeUnit.SECONDS))
        assertEquals(1, calls.finished.get())
        assertEquals(4L, calls.summary.get().activeSteps)
        val sink = sinks.made.single()
        val end = 2L * sr // one second of count-in at 240 BPM, then one second of practice
        assertTrue("written ${sink.written.get()} of $end", sink.written.get() >= end)
        // Every frame reached the device exactly once, in order: the same audio as rendering it straight through.
        val heard = sink.samples()
        val expected = StepRenderer(sr, ChordChangeScript(2, sounds, sr, seconds = 1), 240).renderSeconds(heard.size.toDouble() / sr)
        assertEquals(expected.size, heard.size)
        for (i in heard.indices) assertEquals("frame $i", expected[i], heard[i], 0f)
    }

    @Test
    fun writesThatTakeNothingAreAFailureNotProgress() {
        val sinks = FakeSinks { FakeSink(zeroAfterWrites = 5) }
        val engine = PracticeEngine(sr, sinks)
        val calls = Calls()
        engine.start(ChordChangeScript(2, sounds, sr, seconds = 1), 240, calls.onFinished, calls.onFailure)
        assertTrue(calls.done.await(5, TimeUnit.SECONDS))
        assertEquals(1, calls.failed.get())
        assertEquals(0, calls.finished.get())
        assertEquals(5L * PracticeEngine.ChunkFrames, sinks.made.single().written.get())
        assertTrue(waitUntil { sinks.made.single().released })
    }

    @Test
    fun aDrainThatNeverReachesTheEndIsAFailureNotCompletion() {
        val sinks = FakeSinks { FakeSink(stallPlayedAt = sr.toLong()) }
        val engine = PracticeEngine(sr, sinks)
        val calls = Calls()
        engine.start(ChordChangeScript(2, sounds, sr, seconds = 1), 240, calls.onFinished, calls.onFailure)
        assertTrue(calls.done.await(10, TimeUnit.SECONDS))
        assertEquals(0, calls.finished.get())
        assertEquals(1, calls.failed.get())
        assertTrue(waitUntil { sinks.made.single().released })
    }

    @Test
    fun aStartThatThrowsStillReleasesTheStream() {
        val sinks = FakeSinks { FakeSink(failOnStart = true) }
        val engine = PracticeEngine(sr, sinks)
        val calls = Calls()
        engine.start(loop(), 60, calls.onFinished, calls.onFailure)
        assertTrue(calls.done.await(5, TimeUnit.SECONDS))
        assertEquals(1, calls.failed.get())
        assertTrue(sinks.made.single().released)
        assertEquals(0, engine.openStreams)
        assertFalse(engine.isRunning)
    }

    // ---- #4 What is being heard ----------------------------------------------------------------------------------

    @Test
    fun nothingIsHighlightedUntilSoundHasStarted() {
        val sinks = FakeSinks { FakeSink(manualHead = true) }
        val engine = PracticeEngine(sr, sinks)
        engine.start(loop(), 120)
        assertTrue(waitUntil { sinks.made.isNotEmpty() && sinks.made[0].written.get() > sr })
        val sink = sinks.made[0]
        // Plenty written, but the head hasn't moved: step 0 must not light up yet.
        val before = engine.playhead()
        assertNotNull(before)
        assertEquals(0L, before!!.headFrame)
        assertNull(before.mark)
        sink.played = 1
        assertEquals(0L, engine.playhead()!!.mark!!.step)
        sink.played = 24_000 // 120 BPM: one step every 24 000 frames
        assertEquals(1L, engine.playhead()!!.mark!!.step)
        engine.stop()
    }

    @Test
    fun presentationTimestampsAccountForOutputLatency() {
        val now = AtomicLong(1_000_000_000L)
        val sinks = FakeSinks { FakeSink(manualHead = true, latencyFrames = 4_800, clock = now::get) }
        val engine = PracticeEngine(sr, sinks, nanoClock = now::get)
        engine.start(loop(), 120)
        assertTrue(waitUntil { sinks.made.isNotEmpty() && sinks.made[0].written.get() > 2L * sr })
        val sink = sinks.made[0]
        // The mixer has taken 26 000 frames, but the speaker is 100 ms (4 800 frames) behind it: still step 0.
        sink.played = 26_000
        val p = engine.playhead()!!
        assertEquals(21_200L, p.headFrame)
        assertEquals(0L, p.mark!!.step)
        // 10 ms after the device's last timestamp, 480 more frames have been heard (still behind the head).
        sink.fixedTimestamp = SinkTimestamp(22_000, now.get())
        now.addAndGet(10_000_000L)
        assertEquals(22_480L, engine.playhead()!!.headFrame)
        // Extrapolation never runs past what the mixer has taken.
        now.addAndGet(1_000_000_000L)
        assertEquals(26_000L, engine.playhead()!!.headFrame)
        engine.stop()
    }

    @Test
    fun theHeadCounterWrapsWithoutJumping() {
        // The 32-bit head starts 1 000 frames before it wraps to 0.
        val sinks = FakeSinks { FakeSink(manualHead = true, headBase = 0xFFFFFFFFL - 999) }
        val engine = PracticeEngine(sr, sinks)
        engine.start(loop(), 120)
        assertTrue(waitUntil { sinks.made.isNotEmpty() && sinks.made[0].written.get() > 2L * sr })
        val sink = sinks.made[0]
        val seen = ArrayList<Long>()
        for (played in listOf(500L, 999L, 1_000L, 1_001L, 30_000L, 60_000L)) {
            sink.played = played
            seen += engine.playhead()!!.headFrame
        }
        assertEquals(listOf(500L, 999L, 1_000L, 1_001L, 30_000L, 60_000L), seen)
        assertEquals(2L, engine.playhead()!!.mark!!.step)
        engine.stop()
    }

    @Test
    fun presentationClockUnwrapsAndNeverGoesBack() {
        val clock = PresentationClock(sr)
        clock.reset(0xFFFF_FF00L)
        assertEquals(0x80L, clock.head(0xFFFF_FF80L))
        assertEquals(0x180L, clock.head(0x80L)) // across the wrap
        // Many wraps' worth of frames, read often enough, count up without limit.
        var raw = 0x80L
        var expected = 0x180L
        repeat(20) {
            raw = (raw + 0x7000_0000L) and 0xFFFFFFFFL
            expected += 0x7000_0000L
            assertEquals(expected, clock.head(raw))
        }
        assertTrue(expected > 0xFFFFFFFFL)
        // A counter that jumps backwards (flush, route change) holds the position, then follows on.
        val held = clock.head((raw - 5_000) and 0xFFFFFFFFL)
        assertEquals(expected, held)
        assertEquals(expected + 100, clock.head((raw - 4_900) and 0xFFFFFFFFL))

        // Heard position: timestamps behind the head are used; nonsense ones are not; it never goes back.
        val c = PresentationClock(sr)
        c.reset(0)
        assertEquals(9_000L, c.heard(10_000, SinkTimestamp(9_000, 5_000_000L), 5_000_000L, submitted = 20_000))
        // A timestamp from the future of the head is ignored (falls back to the head).
        assertEquals(10_500L, c.heard(10_500, SinkTimestamp(15_000, 5_000_000L), 5_000_000L, submitted = 20_000))
        // A timestamp that would move it back doesn't.
        assertEquals(10_500L, c.heard(10_600, SinkTimestamp(9_100, 5_000_000L), 5_000_000L, submitted = 20_000))
        // A stale one is ignored too.
        assertEquals(11_000L, c.heard(11_000, SinkTimestamp(1_000, 0L), PresentationClock.MaxAgeNanos + 1, submitted = 20_000))
        // Never ahead of what was written.
        assertEquals(12_000L, c.heard(15_000, null, 0L, submitted = 12_000))
        // A route-change timestamp reset far behind the head falls back to the head instead of freezing.
        val far = 5L * sr
        assertEquals(far, c.heard(far, SinkTimestamp(500L, 5_000_000L), 5_000_000L, submitted = far + 1_000))
        assertNull(c.heard(null, null, 0L, submitted = 12_000))
    }

    @Test
    fun theHighlightedSlotShowsTheStrokeThatWasQueuedNotTheLatestEdit() {
        val grid = StrumGrid(null, "", 4, Subdivision.Eighth, parseStrokes("DDDDDDDD")!!)
        val live = StrumLive(grid, click = false, strums = true, strumGain = 1f)
        val r = StepRenderer(sr, StrumScript(live, sounds, countIn = false), 120)
        // The audio thread is a few steps ahead of the speaker.
        r.renderSeconds(1.2)
        // The user changes slot 1 to an up while slot 1 is already queued as a down.
        val edited = grid.copy(strokes = parseStrokes("DUDDDDDD")!!)
        live.grid = edited
        val slot1 = r.marks().first { it.step == 1L }
        val heard = PracticePlayhead(slot1.frame + 10, r.markAt(slot1.frame + 10), r.activeStartFrame, r.endFrame, sr)
        val frame = strumFrame(heard, edited, 0)
        assertEquals(1, frame.slot)
        assertEquals("what is sounding, not the edit", StrumDir.Down, frame.stroke)
        // The next time round, slot 1 is played (and shown) as the edit.
        r.renderSeconds(2.0)
        val next = r.marks().first { it.step == 9L }
        assertEquals(StrumDir.Up, strumFrame(PracticePlayhead(next.frame, next, 0L, null, sr), edited, 0).stroke)
    }

    // ---- #5 End of the minute ------------------------------------------------------------------------------------

    @Test
    fun slowingDownDuringTheMinuteStillEndsWithASmoothFadeToSilence() {
        val r = StepRenderer(sr, ChordChangeScript(2, sounds, sr), 60)
        // Tap Slower during the first active beat: from then on beats are 60/59 s apart, and the last one lands
        // about 17 ms before the end of the minute.
        val head = r.renderSeconds(4.5)
        r.bpm = 59
        val tail = r.renderSeconds(61.0)
        val audio = head + tail
        val end = r.endFrame!!.toInt()
        assertEquals(64 * sr, end)
        val last = r.marks().last()
        assertTrue("last beat ${end - last.frame} frames before the end", end - last.frame in 700L..900L)
        // Silence from the end frame on, reached smoothly: the last sample before it is tiny and no step is abrupt.
        assertEquals(0f, audio.peak(end, audio.size), 0f)
        assertTrue(abs(audio[end - 1]) <= 1f / StepRenderer.FadeFrames + 1e-6f)
        var jump = 0f
        for (i in end - 2 * StepRenderer.FadeFrames until end + 1) jump = maxOf(jump, abs(audio[i] - audio[i - 1]))
        assertTrue("largest step near the end $jump", jump < 0.1f)
        // The summary says the tempo changed.
        val s = r.summary()
        assertEquals(PracticeSummary(59, 60, 59, 60, 59).copy(activeSteps = s.activeSteps), s)
        assertFalse(s.steadyTempo)
    }

    @Test
    fun theLastBeatOfTheMinuteShowsTheFinishNotAnotherChord() {
        val r = StepRenderer(sr, ChordChangeScript(3, sounds, sr), 60)
        r.renderSeconds(65.0)
        val marks = r.marks()
        fun frameAt(m: com.celestiallemon.tuner.practice.StepMark) =
            chordDrillFrame(PracticePlayhead(m.frame + 100, m, r.activeStartFrame, r.endFrame, sr), 3)
        val last = frameAt(marks.last())
        assertEquals(DrillPhase.Active, last.phase)
        assertTrue(last.finalBeat)
        assertEquals(60L, last.changes)
        val beforeLast = frameAt(marks[marks.size - 2])
        assertFalse(beforeLast.finalBeat)
        // A count-in beat is never the last.
        val countIn = com.celestiallemon.tuner.practice.StepMark(1, sr.toLong(), sr.toLong(), 60)
        assertFalse(chordDrillFrame(PracticePlayhead(sr + 100L, countIn, null, null, sr), 3).finalBeat)
    }

    @Test
    fun theSummarySaysWhetherTheTempoChanged() {
        assertEquals("at 70 BPM", ChordDrillResult(70, 70, listOf("C", "G")).tempoLabel)
        val mixed = ChordDrillResult(66, 72, listOf("C", "G"), minBpm = 60, maxBpm = 72)
        assertFalse(mixed.steadyTempo)
        assertEquals("at 60–72 BPM, ending at 72", mixed.tempoLabel)
    }

    // ---- #9 Headroom ----------------------------------------------------------------------------------------------

    @Test
    fun fastSixteenthsWithTheClickNeverClip() {
        val grid = StrumGrid(null, "", 4, Subdivision.Sixteenth, parseStrokes("UDUDUDUDUDUDUDUD")!!)
        for (bpm in listOf(120, 180, 209, 230, 250)) {
            val live = StrumLive(grid, click = true, strums = true, strumGain = ListenStrumGain)
            val audio = StepRenderer(sr, StrumScript(live, sounds, countIn = false), bpm).renderSeconds(8.0)
            val peak = audio.peak(0, audio.size)
            assertTrue("peak $peak at $bpm BPM", peak < SoftCeiling)
            // No flat-topped runs (the sign of a hard clip).
            var run = 0
            var longest = 0
            for (i in 1 until audio.size) {
                run = if (abs(audio[i]) > 0.9f && audio[i] == audio[i - 1]) run + 1 else 0
                longest = maxOf(longest, run)
            }
            assertEquals("flat top at $bpm BPM", 0, longest)
        }
    }

    @Test
    fun theLimiterIsTransparentBelowTheKneeAndBoundedAbove() {
        assertEquals(0.5f, softLimit(0.5f), 0f)
        assertEquals(-0.7f, softLimit(-0.7f), 0f)
        var last = 0f
        for (i in 0..400) {
            val y = softLimit(i / 100f)
            assertTrue(y >= last && y < SoftCeiling)
            last = y
        }
        assertEquals(-softLimit(3f), softLimit(-3f), 0f)
    }

    // ---- #7 Loop order ---------------------------------------------------------------------------------------------

    @Test
    fun chordsMoveOnePlaceAtATime() {
        val loop = listOf("C", "G", "D", "Em")
        assertEquals(listOf("C", "D", "G", "Em"), moveChord(loop, "D", -1))
        assertEquals(listOf("G", "C", "D", "Em"), moveChord(loop, "C", 1))
        assertEquals(loop, moveChord(loop, "C", -1))
        assertEquals(loop, moveChord(loop, "Em", 1))
        assertEquals(loop, moveChord(loop, "F", 1))
        // Moving one chord across the whole loop and back restores it.
        var l = loop
        repeat(3) { l = moveChord(l, "C", 1) }
        assertEquals(listOf("G", "D", "Em", "C"), l)
        repeat(3) { l = moveChord(l, "C", -1) }
        assertEquals(loop, l)
    }
}
