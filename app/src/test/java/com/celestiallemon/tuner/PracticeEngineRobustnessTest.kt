package com.celestiallemon.tuner

import com.celestiallemon.tuner.playalong.StrumDir
import com.celestiallemon.tuner.practice.ChordChangeScript
import com.celestiallemon.tuner.practice.ChordDrillResult
import com.celestiallemon.tuner.practice.DrillPhase
import com.celestiallemon.tuner.practice.ListenStrumGain
import com.celestiallemon.tuner.practice.PcmSink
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
import com.celestiallemon.tuner.practice.moveChordAt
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
import java.util.concurrent.atomic.AtomicBoolean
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

    @Test
    fun concurrentStartCallsLeaveOnlyTheWinnerRunningAndZeroOrphans() {
        val sinks = FakeSinks { FakeSink(blockAfterWrites = 2) }
        val engine = PracticeEngine(sr, sinks)

        fun raceCallers(count: Int): List<Long> {
            val ready = CountDownLatch(count)
            val go = CountDownLatch(1)
            val ids = LongArray(count)
            val calls = List(count) { Calls() }
            val callers = List(count) { i ->
                Thread {
                    ready.countDown()
                    go.await()
                    ids[i] = engine.start(loop(), 60 + i, calls[i].onFinished, calls[i].onFailure)
                }.apply { start() }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            callers.forEach { it.join(10_000) }
            assertEquals("no callbacks during concurrent start", 0, calls.sumOf { it.finished.get() + it.failed.get() })
            return ids.toList()
        }

        // Round 1: concurrent starts from idle.
        val round1 = raceCallers(4)
        val winner1 = round1.max()
        assertTrue(engine.isRunning)
        assertEquals(winner1, engine.sessionId)
        assertTrue(waitUntil { sinks.made.any { !it.released && it.writing } })
        assertEquals("only the winning sink stays open", 1, sinks.made.count { !it.released })
        assertEquals(1, engine.openStreams)
        assertEquals("never two sinks open at once", 1, sinks.maxOpen.get())

        // Round 2: concurrent starts replacing an already running session.
        val round2 = raceCallers(4)
        val winner2 = round2.max()
        assertTrue(winner2 > winner1)
        assertTrue(engine.isRunning)
        assertEquals(winner2, engine.sessionId)
        assertTrue(waitUntil { sinks.made.any { !it.released && it.writing } })
        assertEquals("still only one active sink", 1, sinks.made.count { !it.released })
        assertEquals(1, engine.openStreams)
        assertEquals(1, sinks.maxOpen.get())

        // Stopping must cancel and release the winning sink with zero orphaned workers.
        engine.stop()
        assertFalse(engine.isRunning)
        assertNull(engine.sessionId)
        assertTrue(waitUntil { engine.openStreams == 0 && sinks.made.all { it.released } })
        val workerNames = (round1 + round2).map { "practice-audio-$it" }.toSet()
        assertTrue(
            "zero orphaned practice-audio worker threads",
            waitUntil { Thread.getAllStackTraces().keys.none { it.name in workerNames && it.isAlive } },
        )
    }

    @Test
    fun stopReturnsWithinJoinBoundWhenSinkIsStalledInRelease() {
        val enteredRelease = CountDownLatch(1)
        val allowRelease = CountDownLatch(1)
        val index = AtomicInteger()
        val sinks = FakeSinks {
            if (index.getAndIncrement() == 0) {
                FakeSink(
                    failAfterWrites = 2,
                    onRelease = {
                        enteredRelease.countDown()
                        allowRelease.await(10, TimeUnit.SECONDS)
                    },
                )
            } else {
                FakeSink(writeDelayMs = 2)
            }
        }
        val engine = PracticeEngine(sr, sinks)
        val calls = Calls()
        try {
            engine.start(loop(), 60, calls.onFinished, calls.onFailure)
            assertTrue("worker entered sink.release()", enteredRelease.await(5, TimeUnit.SECONDS))

            val t0 = System.nanoTime()
            engine.stop()
            val tookMs = (System.nanoTime() - t0) / 1_000_000

            assertEquals("stop returned without waiting for stalled release()", 1L, allowRelease.count)
            assertTrue("stop took $tookMs ms (expected bounded by StopJoinMs)", tookMs < PracticeEngine.StopJoinMs + 500)
            assertFalse(engine.isRunning)
            assertNull(engine.sessionId)

            // Unblock release() and confirm cleanup finishes without firing callbacks or leaking the sink gate.
            allowRelease.countDown()
            assertTrue(waitUntil { sinks.made[0].released && engine.openStreams == 0 })
            Thread.sleep(50)
            assertEquals(0, calls.finished.get() + calls.failed.get())

            engine.start(loop(), 60)
            assertTrue(waitUntil { sinks.made.size == 2 && sinks.made[1].started })
            engine.stop()
            assertTrue(sinks.made[1].released)
            assertEquals(0, engine.openStreams)
        } finally {
            allowRelease.countDown()
        }
    }

    @Test
    fun stopStaysBoundedWhenCancelCapturesSinkBeforeReleaseBlocksInterrupt() {
        val nativeLock = Any()
        val enteredWrite = CountDownLatch(1)
        val interruptEntered = CountDownLatch(1)
        val releaseAcquiredLock = CountDownLatch(1)
        val allowRelease = CountDownLatch(1)
        val interruptFinished = CountDownLatch(1)
        val firstReleased = AtomicBoolean(false)
        val secondSink = FakeSink(writeDelayMs = 2)
        val sinkIndex = AtomicInteger()

        val racingSink = object : PcmSink {
            private val writes = AtomicInteger()
            override fun start() {}
            override fun write(buffer: FloatArray, offset: Int, count: Int): Int {
                if (writes.incrementAndGet() >= 2) {
                    enteredWrite.countDown()
                    interruptEntered.await(10, TimeUnit.SECONDS)
                    return -1
                }
                return count
            }
            override fun headPosition(): Long = 0L
            override fun interrupt() {
                interruptEntered.countDown()
                releaseAcquiredLock.await(10, TimeUnit.SECONDS)
                synchronized(nativeLock) {
                    // Simulates AudioTrack.pause()/flush() blocked on the native state lock held by release().
                }
                interruptFinished.countDown()
            }
            override fun release() {
                synchronized(nativeLock) {
                    releaseAcquiredLock.countDown()
                    allowRelease.await(10, TimeUnit.SECONDS)
                    firstReleased.set(true)
                }
            }
        }

        val engine = PracticeEngine(sr, { if (sinkIndex.getAndIncrement() == 0) racingSink else secondSink })
        val calls = Calls()
        try {
            engine.start(loop(), 60, calls.onFinished, calls.onFailure)
            assertTrue("worker reached blocking write", enteredWrite.await(5, TimeUnit.SECONDS))

            val t0 = System.nanoTime()
            engine.stop()
            val tookMs = (System.nanoTime() - t0) / 1_000_000

            assertEquals("cancel() captured sink before release() and invoked interrupt()", 0L, interruptEntered.count)
            assertTrue("worker entered release() and acquired native lock", releaseAcquiredLock.await(1, TimeUnit.SECONDS))
            assertEquals("interrupt() was still blocked behind release() when stop() returned", 1L, interruptFinished.count)
            assertEquals("stop() returned without waiting for stalled release()", 1L, allowRelease.count)
            assertTrue("stop took $tookMs ms (expected bounded by StopJoinMs)", tookMs < PracticeEngine.StopJoinMs + 400)
            assertFalse(engine.isRunning)
            assertNull(engine.sessionId)

            // Unblock release() and verify both release() and interrupt() finish cleanly with zero callbacks.
            allowRelease.countDown()
            assertTrue("interrupt() finished once release() unblocked", interruptFinished.await(5, TimeUnit.SECONDS))
            assertTrue(waitUntil { firstReleased.get() && engine.openStreams == 0 })
            Thread.sleep(50)
            assertEquals(0, calls.finished.get() + calls.failed.get())

            // Rapid repeated start/stop cycles work cleanly and never leak runaway interrupt threads.
            repeat(15) {
                engine.start(loop(), 60)
                engine.stop()
            }
            assertTrue(waitUntil { engine.openStreams == 0 })
            val interruptThreads = Thread.getAllStackTraces().keys.count { it.name.startsWith("practice-interrupt-") && it.isAlive }
            assertTrue("expected cached interrupt pool to reuse threads (found $interruptThreads)", interruptThreads < 15)
            assertTrue(
                "expected idle interrupt helper threads to expire cleanly",
                waitUntil(3_000) {
                    Thread.getAllStackTraces().keys.none { it.name.startsWith("practice-interrupt-") && it.isAlive }
                },
            )
        } finally {
            interruptEntered.countDown()
            releaseAcquiredLock.countDown()
            allowRelease.countDown()
        }
    }

    @Test
    fun fifthStopInterruptsPromptlyWhileFourPriorInterruptsRemainStalled() {
        val stalledCount = 4
        val enteredWrites = List(stalledCount) { CountDownLatch(1) }
        val interruptUnblocksWrite = List(stalledCount) { CountDownLatch(1) }
        val stalledInterruptsEntered = CountDownLatch(stalledCount)
        val allowStalledInterrupts = CountDownLatch(1)
        val stalledInterruptsFinished = CountDownLatch(stalledCount)
        val fifthSink = FakeSink(blockAfterWrites = 2)
        val sinkIndex = AtomicInteger()

        fun stalledSink(i: Int) = object : PcmSink {
            private val writes = AtomicInteger()
            override fun start() {}
            override fun write(buffer: FloatArray, offset: Int, count: Int): Int {
                if (writes.incrementAndGet() >= 2) {
                    enteredWrites[i].countDown()
                    interruptUnblocksWrite[i].await(10, TimeUnit.SECONDS)
                    return -1
                }
                return count
            }
            override fun headPosition(): Long = 0L
            override fun interrupt() {
                stalledInterruptsEntered.countDown()
                interruptUnblocksWrite[i].countDown()
                allowStalledInterrupts.await(10, TimeUnit.SECONDS)
                stalledInterruptsFinished.countDown()
            }
            override fun release() {}
        }

        val engine = PracticeEngine(sr, {
            val idx = sinkIndex.getAndIncrement()
            if (idx < stalledCount) stalledSink(idx) else fifthSink
        })
        try {
            for (i in 0 until stalledCount) {
                engine.start(loop(), 60)
                assertTrue("session $i reached blocking write", enteredWrites[i].await(5, TimeUnit.SECONDS))
                engine.stop()
            }
            assertTrue("all 4 prior interrupts entered and stalled", stalledInterruptsEntered.await(5, TimeUnit.SECONDS))
            assertEquals("first 4 interrupts must still be stalled", stalledCount.toLong(), stalledInterruptsFinished.count)
            assertTrue("sink gate is free before 5th session", waitUntil { engine.openStreams == 0 })

            // Start a 5th session and stop it while the first 4 interrupts remain stalled.
            engine.start(loop(), 60)
            assertTrue("5th sink reached blocking write", waitUntil { fifthSink.writing })
            val t0 = System.nanoTime()
            engine.stop()
            val tookMs = (System.nanoTime() - t0) / 1_000_000

            assertEquals("first 4 interrupts remained stalled", stalledCount.toLong(), stalledInterruptsFinished.count)
            assertEquals("stall latch still held", 1L, allowStalledInterrupts.count)
            assertTrue("5th sink was interrupted immediately", fifthSink.interrupted)
            assertTrue("5th sink was released before stop returned", fifthSink.released)
            assertTrue("5th stop took $tookMs ms (must not queue behind stalled interrupts)", tookMs < 300)
            assertEquals(0, engine.openStreams)
            assertFalse(engine.isRunning)
        } finally {
            allowStalledInterrupts.countDown()
            interruptUnblocksWrite.forEach { it.countDown() }
            engine.stop()
            assertTrue("stalled interrupts exited cleanly", stalledInterruptsFinished.await(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun stopDoesNotBlockOnStalledFailureOrCompletionCallback() {
        val enteredFailure = CountDownLatch(1)
        val allowFailureReturn = CountDownLatch(1)
        val failureDone = CountDownLatch(1)
        val enteredFinished = CountDownLatch(1)
        val allowFinishedReturn = CountDownLatch(1)
        val finishedDone = CountDownLatch(1)

        val failEngine = PracticeEngine(sr, FakeSinks { FakeSink(failAfterWrites = 2) })
        val finishEngine = PracticeEngine(sr, FakeSinks())
        try {
            // Case 1: stalled onFailure callback must not hold engine lock across stop().
            failEngine.start(
                loop(),
                60,
                onFailure = {
                    enteredFailure.countDown()
                    allowFailureReturn.await(10, TimeUnit.SECONDS)
                    failureDone.countDown()
                },
            )
            assertTrue("entered onFailure callback", enteredFailure.await(5, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            failEngine.stop()
            val failStopMs = (System.nanoTime() - t0) / 1_000_000
            assertEquals("onFailure callback remained blocked during stop()", 1L, allowFailureReturn.count)
            assertEquals("onFailure had not returned yet", 1L, failureDone.count)
            assertTrue("stop() took $failStopMs ms while onFailure was stalled", failStopMs < 200)
            assertFalse(failEngine.isRunning)
            assertNull(failEngine.sessionId)
            assertEquals(0, failEngine.openStreams)
            allowFailureReturn.countDown()
            assertTrue("onFailure exited cleanly after unblocking", failureDone.await(5, TimeUnit.SECONDS))

            // Case 2: stalled onFinished callback must not hold engine lock across stop().
            finishEngine.start(
                ChordChangeScript(2, sounds, sr, seconds = 1),
                240,
                onFinished = {
                    enteredFinished.countDown()
                    allowFinishedReturn.await(10, TimeUnit.SECONDS)
                    finishedDone.countDown()
                },
            )
            assertTrue("entered onFinished callback", enteredFinished.await(5, TimeUnit.SECONDS))
            val t1 = System.nanoTime()
            finishEngine.stop()
            val finishStopMs = (System.nanoTime() - t1) / 1_000_000
            assertEquals("onFinished callback remained blocked during stop()", 1L, allowFinishedReturn.count)
            assertEquals("onFinished had not returned yet", 1L, finishedDone.count)
            assertTrue("stop() took $finishStopMs ms while onFinished was stalled", finishStopMs < 200)
            assertFalse(finishEngine.isRunning)
            assertNull(finishEngine.sessionId)
            assertEquals(0, finishEngine.openStreams)
            allowFinishedReturn.countDown()
            assertTrue("onFinished exited cleanly after unblocking", finishedDone.await(5, TimeUnit.SECONDS))
        } finally {
            allowFailureReturn.countDown()
            allowFinishedReturn.countDown()
            failEngine.stop()
            finishEngine.stop()
        }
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
    fun presentationClockUnwraps32BitAudioTimestampWraparound() {
        val clock = PresentationClock(sr)
        val base = 0xFFFF_FE00L
        clock.reset(base)
        val t = 1_000_000_000L

        // Before wrap: raw head at +384, timestamp 256 frames behind it.
        assertEquals(128L, clock.heard(0xFFFF_FF80L, SinkTimestamp(0xFFFF_FE80L, t), t, submitted = 100_000L))
        // Raw head has wrapped past 2^32 (+768), while timestamp is still just before the wrap (+384).
        assertEquals(384L, clock.heard(0x0000_0100L, SinkTimestamp(0xFFFF_FF80L, t), t, submitted = 100_000L))
        // Both raw head (+1280) and timestamp (+1024) have wrapped past 2^32.
        assertEquals(1_024L, clock.heard(0x0000_0300L, SinkTimestamp(0x0000_0200L, t), t, submitted = 100_000L))

        // Across many 32-bit wraps (> 2^32 total frames), wrapped 32-bit timestamps stay 64-bit monotonic.
        var raw = 0x0000_0300L
        var expectedHead = 1_280L
        repeat(20) {
            raw = (raw + 0x7000_0000L) and 0xFFFFFFFFL
            expectedHead += 0x7000_0000L
            val tsRaw = (raw - 4_800L) and 0xFFFFFFFFL
            assertEquals(expectedHead - 4_800L, clock.heard(raw, SinkTimestamp(tsRaw, t), t, submitted = expectedHead + 1_000L))
        }
        assertTrue(expectedHead > 0x1_0000_0000L)

        // End-to-end with PracticeEngine crossing a 32-bit wrap with output latency.
        val now = AtomicLong(t)
        val sinks = FakeSinks { FakeSink(manualHead = true, headBase = 0xFFFF_F000L, latencyFrames = 4_800L, clock = now::get) }
        val engine = PracticeEngine(sr, sinks, nanoClock = now::get)
        engine.start(loop(), 120)
        assertTrue(waitUntil { sinks.made.isNotEmpty() && sinks.made[0].written.get() > 2L * sr })
        val sink = sinks.made[0]
        // At played = 6 000, rawHead has wrapped past 2^32 while timestamp (played - 4 800 = 1 200) has not wrapped yet.
        sink.played = 6_000L
        assertEquals(1_200L, engine.playhead()!!.headFrame)
        // At played = 12 000, both rawHead and timestamp have wrapped past 2^32.
        sink.played = 12_000L
        assertEquals(7_200L, engine.playhead()!!.headFrame)
        engine.stop()
    }

    @Test
    fun futurePresentationTimestampProjectsBackwardAndDoesNotCompleteDrainEarly() {
        val t0 = 1_000_000_000L

        // <= 5 ms in the future: project backward cleanly instead of snapping to ts.framePosition.
        val near = PresentationClock(sr)
        near.reset(0)
        assertEquals(
            10_000L - 192L,
            near.heard(10_000L, SinkTimestamp(10_000L, t0 + 4_000_000L), t0, submitted = 10_000L),
        )

        // > 5 ms in the future: project backward cleanly without falling back to raw head.
        val far = PresentationClock(sr)
        far.reset(0)
        assertEquals(
            10_000L - 2_400L,
            far.heard(10_000L, SinkTimestamp(10_000L, t0 + 50_000_000L), t0, submitted = 10_000L),
        )
        // Clamped at >= 0 when framePosition is smaller than the backward projection.
        val clampZero = PresentationClock(sr)
        clampZero.reset(0)
        assertEquals(
            0L,
            clampZero.heard(4_800L, SinkTimestamp(100L, t0 + 50_000_000L), t0, submitted = 4_800L),
        )

        // End-to-end drain check: neither > 5 ms nor <= 5 ms future presentation timestamps finish drain early.
        val now = AtomicLong(t0)
        val sinks = FakeSinks { FakeSink(manualHead = true, clock = now::get) }
        val engine = PracticeEngine(sr, sinks, nanoClock = now::get)
        val calls = Calls()
        engine.start(ChordChangeScript(2, sounds, sr, seconds = 1), 240, calls.onFinished, calls.onFailure)
        val endFrame = 2L * sr // 1s count-in + 1s active at 240 BPM
        assertTrue(waitUntil { (sinks.made.singleOrNull()?.written?.get() ?: 0L) >= endFrame })
        val sink = sinks.made.single()
        sink.fixedTimestamp = SinkTimestamp(endFrame, t0 + 50_000_000L) // 50 ms in the future
        sink.played = endFrame

        Thread.sleep(40)
        assertEquals("drain must not finish while presentation is 50 ms in the future", 0, calls.finished.get())
        assertEquals(endFrame - 2_400L, engine.playhead()!!.headFrame)

        // Advance to 4 ms before presentation (<= 5 ms): still must not finish early.
        now.set(t0 + 46_000_000L)
        Thread.sleep(40)
        assertEquals("drain must not finish while presentation is 4 ms in the future", 0, calls.finished.get())
        assertEquals(endFrame - 192L, engine.playhead()!!.headFrame)

        // Advance to presentation time: drain finishes cleanly.
        now.set(t0 + 50_000_000L)
        assertTrue(calls.done.await(5, TimeUnit.SECONDS))
        assertEquals(1, calls.finished.get())
        assertEquals(0, calls.failed.get())
    }

    @Test
    fun fractionalFuturePresentationTimestampFloorsBelowEndFrameAndDoesNotCompleteDrainEarly() {
        val t0 = 1_000_000_000L
        val endFrame = 2L * sr // 96 000 frames

        // 1 us in the future = 0.048 frames ahead -> must floor to endFrame - 1, not round up to endFrame.
        val clock = PresentationClock(sr)
        clock.reset(0)
        assertEquals(endFrame - 1L, clock.heard(endFrame, SinkTimestamp(endFrame, t0 + 1_000L), t0, submitted = endFrame))

        // 1 ns in the future -> still strictly below endFrame.
        val oneNano = PresentationClock(sr)
        oneNano.reset(0)
        assertEquals(endFrame - 1L, oneNano.heard(endFrame, SinkTimestamp(endFrame, t0 + 1L), t0, submitted = endFrame))

        // Exact integer frame boundary (125 us at 48 kHz = 6.0 frames) vs 1 ns past it (6.000048 -> ceil 7).
        val exactBoundary = PresentationClock(sr)
        exactBoundary.reset(0)
        assertEquals(endFrame - 6L, exactBoundary.heard(endFrame, SinkTimestamp(endFrame, t0 + 125_000L), t0, submitted = endFrame))
        val justPastBoundary = PresentationClock(sr)
        justPastBoundary.reset(0)
        assertEquals(endFrame - 7L, justPastBoundary.heard(endFrame, SinkTimestamp(endFrame, t0 + 125_001L), t0, submitted = endFrame))

        // Over 1 second in the future with fractional tail (48 000.000048 frames -> ceil 48 001).
        val overOneSecond = PresentationClock(sr)
        overOneSecond.reset(0)
        assertEquals(
            endFrame - sr - 1L,
            overOneSecond.heard(endFrame, SinkTimestamp(endFrame, t0 + 1_000_000_001L), t0, submitted = endFrame),
        )

        // End-to-end PracticeEngine drain check at endFrame with ts.nanoTime = nowNanos + 1_000L.
        val now = AtomicLong(t0)
        val sinks = FakeSinks { FakeSink(manualHead = true, clock = now::get) }
        val engine = PracticeEngine(sr, sinks, nanoClock = now::get)
        val calls = Calls()
        engine.start(ChordChangeScript(2, sounds, sr, seconds = 1), 240, calls.onFinished, calls.onFailure)
        assertTrue(waitUntil { (sinks.made.singleOrNull()?.written?.get() ?: 0L) >= endFrame })
        val sink = sinks.made.single()
        sink.fixedTimestamp = SinkTimestamp(endFrame, t0 + 1_000L)
        sink.played = endFrame

        Thread.sleep(40)
        assertEquals("drain must not finish while presentation is 1 us in the future", 0, calls.finished.get())
        assertTrue("projected frame must stay < endFrame", engine.playhead()!!.headFrame < endFrame)
        assertEquals(endFrame - 1L, engine.playhead()!!.headFrame)

        // Once the clock reaches ts.nanoTime, drain completes cleanly.
        now.set(t0 + 1_000L)
        assertTrue(calls.done.await(5, TimeUnit.SECONDS))
        assertEquals(1, calls.finished.get())
        assertEquals(0, calls.failed.get())
    }

    @Test
    fun concurrentPlayheadAndDrainSamplingNeverDoubleCountsOrCompletesEarly() {
        val endFrame = 2_000L
        val played = AtomicLong(0L)
        val written = AtomicLong(0L)
        val uiThreadName = "playhead-probe-ui"
        val uiSampleStarted = AtomicReference<CountDownLatch>()
        val allowUiSampleReturn = AtomicReference<CountDownLatch>()

        val sink = object : PcmSink {
            override fun start() {}
            override fun write(buffer: FloatArray, offset: Int, count: Int): Int {
                written.addAndGet(count.toLong())
                return count
            }
            override fun headPosition(): Long = played.get()
            override fun timestamp(): SinkTimestamp? {
                if (Thread.currentThread().name == uiThreadName) {
                    uiSampleStarted.get()?.countDown()
                    allowUiSampleReturn.get()?.await(5, TimeUnit.SECONDS)
                }
                return null
            }
            override fun interrupt() {}
            override fun release() {}
        }

        val timed = object : StepScript {
            override val stepsPerBeat = 1
            override val countInSteps = 0
            override val activeFrames = endFrame
            override fun cue(step: Long) = StepCue.Silent
        }

        val engine = PracticeEngine(sr, { sink })
        val calls = Calls()
        try {
            engine.start(timed, 60, calls.onFinished, calls.onFailure)
            assertTrue("worker entered drain", waitUntil { written.get() >= endFrame && engine.playhead() != null })

            // Delay an earlier UI playhead() sample at 1 000 while played advances to 1 500 and drain() keeps polling.
            // Without serialized sampling + clock update, the delayed 1 000 sample moves lastRaw backward and causes
            // the next 1 500 read to double-count +500 frames and complete drain() early at 2 000!
            played.set(1_000L)
            assertEquals(1_000L, engine.playhead()!!.headFrame)

            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            uiSampleStarted.set(started)
            allowUiSampleReturn.set(release)
            val uiSample = AtomicReference<PracticePlayhead?>()
            val uiThread = Thread({ uiSample.set(engine.playhead()) }, uiThreadName).apply { start() }

            assertTrue("UI thread read headPosition(1 000) and paused in timestamp()", started.await(5, TimeUnit.SECONDS))
            played.set(1_500L)
            // Give worker drain() plenty of poll cycles while the UI sample is paused.
            Thread.sleep(60)
            release.countDown()
            uiThread.join(5_000)
            assertFalse(uiThread.isAlive)

            // Let drain() poll 1 500 repeatedly after the delayed UI call returns.
            Thread.sleep(60)
            assertEquals("drain must not complete early at frame 1 500", 0, calls.finished.get())
            assertEquals("no double-counted frames", 1_500L, engine.playhead()!!.headFrame)
            assertTrue("delayed UI sample stayed <= 1 500", (uiSample.get()?.headFrame ?: -1L) <= 1_500L)

            // Repeat once more at 1 500 -> 1 800 to confirm monotonicity across successive reads.
            val started2 = CountDownLatch(1)
            val release2 = CountDownLatch(1)
            uiSampleStarted.set(started2)
            allowUiSampleReturn.set(release2)
            val uiThread2 = Thread({ engine.playhead() }, uiThreadName).apply { start() }
            assertTrue(started2.await(5, TimeUnit.SECONDS))
            played.set(1_800L)
            Thread.sleep(50)
            release2.countDown()
            uiThread2.join(5_000)
            Thread.sleep(50)
            assertEquals("still must not complete early at frame 1 800", 0, calls.finished.get())
            assertEquals(1_800L, engine.playhead()!!.headFrame)

            // Only once the sink genuinely reaches endFrame does drain() finish.
            played.set(endFrame)
            assertTrue(calls.done.await(5, TimeUnit.SECONDS))
            assertEquals(1, calls.finished.get())
            assertEquals(0, calls.failed.get())
        } finally {
            allowUiSampleReturn.get()?.countDown()
            engine.stop()
        }
    }

    @Test
    fun briefTimestampGapRetainsLastAnchorInsteadOfJumpingToRawHead() {
        val clock = PresentationClock(sr)
        clock.reset(0)
        val t0 = 1_000_000_000L

        // Establish a valid anchor 4 800 frames (100 ms) behind raw head.
        assertEquals(5_200L, clock.heard(10_000L, SinkTimestamp(5_200L, t0), t0, submitted = 50_000L))
        // Brief getTimestamp() gap (null) 20 ms later: extrapolate from anchor instead of jumping to rawHead (10 960).
        assertEquals(6_160L, clock.heard(10_960L, null, t0 + 20_000_000L, submitted = 50_000L))
        // Continued brief gap 50 ms later: still follows presentation timeline smoothly.
        assertEquals(7_600L, clock.heard(12_400L, null, t0 + 50_000_000L, submitted = 50_000L))
        // Next valid timestamp continues cleanly with no monotonic lock-out jump.
        assertEquals(8_080L, clock.heard(12_880L, SinkTimestamp(8_080L, t0 + 60_000_000L), t0 + 60_000_000L, submitted = 50_000L))
        // During a gap, extrapolation is still clamped to submitted frames.
        assertEquals(15_000L, clock.heard(18_000L, null, t0 + 560_000_000L, submitted = 15_000L))
        // After prolonged staleness (> MaxAgeNanos), fall back to raw head (clamped to submitted).
        assertEquals(
            20_000L,
            clock.heard(20_000L, null, t0 + 60_000_000L + PresentationClock.MaxAgeNanos + 1L, submitted = 25_000L),
        )

        // A brief gap right after a future presentation timestamp also projects backward without jumping to raw head.
        val futureClock = PresentationClock(sr)
        futureClock.reset(0)
        assertEquals(93_600L, futureClock.heard(96_000L, SinkTimestamp(96_000L, t0 + 50_000_000L), t0, submitted = 96_000L))
        assertEquals(94_080L, futureClock.heard(96_000L, null, t0 + 10_000_000L, submitted = 96_000L))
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
            chordDrillFrame(PracticePlayhead(m.frame + 100, m, r.activeStartFrame, r.endFrame, sr), listOf("C", "G", "D"))
        val last = frameAt(marks.last())
        assertEquals(DrillPhase.Active, last.phase)
        assertTrue(last.finalBeat)
        assertEquals(60L, last.changes)
        val beforeLast = frameAt(marks[marks.size - 2])
        assertFalse(beforeLast.finalBeat)
        // A count-in beat is never the last.
        val countIn = com.celestiallemon.tuner.practice.StepMark(1, sr.toLong(), sr.toLong(), 60)
        assertFalse(chordDrillFrame(PracticePlayhead(sr + 100L, countIn, null, null, sr), listOf("C", "G", "D")).finalBeat)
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
        assertEquals(listOf("C", "D", "G", "Em"), moveChordAt(loop, 2, -1))
        assertEquals(listOf("G", "C", "D", "Em"), moveChordAt(loop, 0, 1))
        assertEquals(loop, moveChordAt(loop, 0, -1))
        assertEquals(loop, moveChordAt(loop, 3, 1))
        assertEquals(loop, moveChordAt(loop, 7, 1))
        // Moving one chord across the whole loop and back restores it.
        var l = loop
        for (i in 0 until 3) l = moveChordAt(l, i, 1)
        assertEquals(listOf("G", "D", "Em", "C"), l)
        for (i in 3 downTo 1) l = moveChordAt(l, i, -1)
        // With a chord in twice, only the one at that place moves.
        assertEquals(listOf("G", "C", "Am", "G"), moveChordAt(listOf("C", "G", "Am", "G"), 1, -1))
        assertEquals(loop, l)
    }
}
