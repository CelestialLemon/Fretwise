package com.celestiallemon.tuner

import com.celestiallemon.tuner.metronome.BeatClock
import com.celestiallemon.tuner.practice.ChordChangeScript
import com.celestiallemon.tuner.practice.ChordCountInBeats
import com.celestiallemon.tuner.practice.DrillPhase
import com.celestiallemon.tuner.practice.PracticeEngine
import com.celestiallemon.tuner.practice.PracticePlayhead
import com.celestiallemon.tuner.practice.PracticeSampleRate
import com.celestiallemon.tuner.practice.PracticeSounds
import com.celestiallemon.tuner.practice.StepCue
import com.celestiallemon.tuner.practice.StepRenderer
import com.celestiallemon.tuner.practice.StepScript
import com.celestiallemon.tuner.practice.chordDrillFrame
import com.celestiallemon.tuner.practice.chordIndexForStep
import com.celestiallemon.tuner.practice.framesPerStep
import com.celestiallemon.tuner.practice.MaxChordChanges
import com.celestiallemon.tuner.practice.appendChord
import com.celestiallemon.tuner.practice.changesIn
import com.celestiallemon.tuner.practice.isPlayableLoop
import com.celestiallemon.tuner.practice.removeChordAt
import com.celestiallemon.tuner.ui.clockLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToLong

/** The standalone practice audio engine and the 1-minute chord-change drill, without a device. */
class PracticeEngineTest {
    private val sr = PracticeSampleRate
    private val sounds = PracticeSounds(sr)

    private fun drill(chords: Int, bpm: Int) = StepRenderer(sr, ChordChangeScript(chords, sounds, sr), bpm)

    /** Renders a drill to its end and returns the renderer and the audio. */
    private fun renderWholeDrill(chords: Int, bpm: Int): Pair<StepRenderer, FloatArray> {
        val r = drill(chords, bpm)
        val audio = r.renderSeconds(ChordCountInBeats * 60.0 / bpm + 61.0)
        return r to audio
    }

    // ---- Count-in, exact minute, clean stop ---------------------------------------------------------------------

    @Test
    fun countInIsOneBarThenExactlySixtySecondsOfChanges() {
        val (r, audio) = renderWholeDrill(chords = 2, bpm = 60)
        val marks = r.marks()
        // Count-in: four beats, one second apart at 60 BPM, before practice starts.
        val activeStart = 4L * sr
        assertEquals(activeStart, r.activeStartFrame)
        assertEquals(activeStart + 60L * sr, r.endFrame)
        assertTrue(r.finished)
        // 60 changes in the minute: beats 0..59 of practice. The beat that would land on 60.000 s is not played.
        assertEquals(60L, r.activeSteps)
        val last = marks.last()
        assertEquals(ChordCountInBeats + 59L, last.step)
        assertEquals(activeStart + 59L * sr, last.frame)
        // Nothing sounds after the minute is up.
        val end = (activeStart + 60L * sr).toInt()
        assertEquals(0f, audio.peak(end + StepRenderer.FadeFrames, audio.size), 0f)
        // But the last change was heard.
        assertTrue(audio.peak(last.frame.toInt(), last.frame.toInt() + 400) > 0.1f)
    }

    @Test
    fun changesPerMinuteEqualTheBpmAtEveryTempo() {
        for (bpm in listOf(30, 41, 60, 73, 97, 120, 144, 199, 250)) {
            val r = drill(3, bpm)
            r.renderSeconds(ChordCountInBeats * 60.0 / bpm + 60.5)
            assertTrue("$bpm finished", r.finished)
            assertEquals("changes at $bpm BPM", bpm.toLong(), r.activeSteps)
            assertEquals(60L * sr, r.endFrame!! - r.activeStartFrame!!)
        }
    }

    @Test
    fun beatsSitOnAnExactGridWithNoDrift() {
        // 70 BPM is 41142.857 frames a beat: rounding every beat down would put the last one 59 frames early.
        val bpm = 70
        val r = drill(2, bpm)
        r.renderSeconds(4 * 60.0 / bpm + 60.5)
        val exact = sr * 60.0 / bpm
        val marks = r.marks()
        for (m in marks) {
            assertEquals("step ${m.step}", (m.step * exact).roundToLong(), m.frame)
            assertEquals(bpm, m.bpm)
            assertTrue(abs(m.periodFrames - exact) <= 1.0)
        }
        // The displayed tempo and the click spacing agree over the whole minute.
        val first = marks.first()
        val last = marks.last()
        val measuredBpm = (last.step - first.step) * 60.0 * sr / (last.frame - first.frame)
        assertEquals(70.0, measuredBpm, 1e-3)
    }

    @Test
    fun clicksSoundExactlyWhereTheStepsAreLogged() {
        val (r, audio) = renderWholeDrill(chords = 3, bpm = 90)
        val marks = r.marks()
        assertTrue(marks.size > 30)
        for (m in marks) {
            val f = m.frame.toInt()
            assertEquals("silence just before step ${m.step}", 0f, audio.peak(f - 200, f), 0f)
            assertTrue("click at step ${m.step}", audio.peak(f, f + 200) > 0.05f)
        }
    }

    @Test
    fun loopStartIsAccentedAndCountInSoundsDifferent() {
        val script = ChordChangeScript(3, sounds, sr)
        assertSame(sounds.countInFirst, script.cue(0).voices.single().first)
        for (s in 1L until ChordCountInBeats) assertSame(sounds.countIn, script.cue(s).voices.single().first)
        // Practice: accent on the first chord of each loop, a plain click on the others.
        val expected = listOf(sounds.accent, sounds.beat, sounds.beat, sounds.accent, sounds.beat, sounds.beat, sounds.accent)
        expected.forEachIndexed { i, sound -> assertSame("active beat $i", sound, script.cue(ChordCountInBeats + i.toLong()).voices.single().first) }
    }

    // ---- Beat order --------------------------------------------------------------------------------------------

    @Test
    fun chordChangesOnEveryBeatInAPredictableLoop() {
        for (n in 2..6) {
            val order = (0 until 3 * n).map { chordIndexForStep(ChordCountInBeats + it.toLong(), ChordCountInBeats, n) }
            assertEquals("loop of $n", (0 until 3 * n).map { it % n }, order)
        }
        for (s in 0 until ChordCountInBeats) assertNull(chordIndexForStep(s.toLong(), ChordCountInBeats, 3))
    }

    @Test
    fun stageShowsCurrentAndNextChordFromThePlayhead() {
        val bpm = 60
        val r = drill(4, bpm)
        r.renderSeconds(70.0)
        fun at(seconds: Double): PracticePlayhead {
            val head = (seconds * sr).roundToLong()
            return PracticePlayhead(head, r.markAt(head), r.activeStartFrame, r.endFrame, sr)
        }
        // Count-in beat 3, halfway through it.
        val countIn = chordDrillFrame(at(2.5), Four)
        assertEquals(DrillPhase.CountIn, countIn.phase)
        assertEquals(3, countIn.countInBeat)
        assertNull(countIn.current)
        assertEquals(0, countIn.next)
        assertEquals(60_000L, countIn.remainingMillis)
        assertEquals(0.5f, countIn.beatFraction, 0.01f)
        // 10.25 s into practice: beat 10 of the minute, chord 10 % 4 = 2, next is 3.
        val active = chordDrillFrame(at(4 + 10.25), Four)
        assertEquals(DrillPhase.Active, active.phase)
        assertEquals(2, active.current)
        assertEquals(3, active.next)
        assertEquals(11L, active.changes)
        assertEquals(49_750L, active.remainingMillis)
        assertEquals(bpm, active.audibleBpm)
        // The last chord loops back to the first.
        val wrap = chordDrillFrame(at(4 + 3.1), Four)
        assertEquals(3, wrap.current)
        assertEquals(0, wrap.next)
        // At the end, nothing is left.
        assertEquals(0L, chordDrillFrame(at(64.0), Four).remainingMillis)
        assertEquals("0:00", clockLabel(0))
        assertEquals("1:00", clockLabel(60_000))
        assertEquals("0:50", clockLabel(49_750))
        // Nothing playing.
        assertEquals(DrillPhase.Ready, chordDrillFrame(null, Four).phase)
    }

    @Test
    fun theLoopIsBuiltOneChordAtATimeAndCanRepeatAChord() {
        // Tapping a chord adds it at the end, even when it's already in the loop.
        var loop = emptyList<String>()
        for (c in listOf("C", "G", "Am", "G")) loop = appendChord(loop, c)
        assertEquals(listOf("C", "G", "Am", "G"), loop)
        // Removing by place takes out that G, not the first one.
        assertEquals(listOf("C", "G", "Am"), removeChordAt(loop, 3))
        assertEquals(listOf("C", "Am", "G"), removeChordAt(loop, 1))
        assertEquals(loop, removeChordAt(loop, 9))
        // Nothing past the longest loop.
        val full = List(MaxChordChanges) { if (it % 2 == 0) "C" else "G" }
        assertEquals(full, appendChord(full, "D"))
        // Playable once it has two chords that aren't all the same.
        assertFalse(isPlayableLoop(emptyList()))
        assertFalse(isPlayableLoop(listOf("C")))
        assertFalse(isPlayableLoop(listOf("C", "C")))
        assertTrue(isPlayableLoop(listOf("C", "C", "G")))
        assertTrue(isPlayableLoop(listOf("G", "C")))
    }

    @Test
    fun aRepeatedChordIsHeldNotCountedAsAChange() {
        // No repeats: every beat is a change, counting the first chord.
        assertEquals(60L, changesIn(listOf("C", "G", "D"), 60))
        // C C G G: a change every other beat.
        assertEquals(1L, changesIn(listOf("C", "C", "G", "G"), 1))
        assertEquals(1L, changesIn(listOf("C", "C", "G", "G"), 2))
        assertEquals(2L, changesIn(listOf("C", "C", "G", "G"), 3))
        assertEquals(30L, changesIn(listOf("C", "C", "G", "G"), 60))
        // Wrapping from the last G back to a first G isn't a change: G C G, G C G, ...
        assertEquals(listOf(1L, 2L, 3L, 3L, 4L, 5L, 5L), (1L..7L).map { changesIn(listOf("G", "C", "G"), it) })
        // Brute force agrees on a mixed loop.
        val loop = listOf("C", "G", "G", "Am", "C")
        for (beats in 0L..40L) {
            val expected = (0 until beats.toInt()).count { it == 0 || loop[it % loop.size] != loop[(it - 1) % loop.size] }.toLong()
            assertEquals("after $beats beats", expected, changesIn(loop, beats))
        }
        assertEquals(0L, changesIn(emptyList(), 10))
    }

    // ---- BPM: before and during practice -------------------------------------------------------------------------

    @Test
    fun liveTempoChangeAppliesFromTheNextBeatAndStaysExact() {
        val r = drill(2, 60)
        // Halfway through active beat 2 (6.5 s), speed up to 120.
        r.renderSeconds(6.5)
        r.bpm = 120
        r.renderSeconds(10.0)
        val marks = r.marks()
        val byStep = marks.associateBy { it.step }
        // Beat at 7.0 s still comes on the old grid; it is the first one scheduled with the new tempo.
        assertEquals(7L * sr, byStep.getValue(7).frame)
        assertEquals(120, byStep.getValue(7).bpm)
        assertEquals(60, byStep.getValue(6).bpm)
        // From then on, beats are exactly half a second apart.
        for (s in 8L..20L) assertEquals(7L * sr + (s - 7) * sr / 2, byStep.getValue(s).frame)
        // The minute still ends exactly 60 s after practice started.
        assertEquals(4L * sr + 60L * sr, r.endFrame)
        // And each logged period matches the spacing of the next beat.
        for (s in 8L..19L) assertEquals(byStep.getValue(s + 1).frame - byStep.getValue(s).frame, byStep.getValue(s).periodFrames)
    }

    @Test
    fun framesPerStepIsTheExactBeatLength() {
        assertEquals(48_000.0, framesPerStep(sr, 60, 1), 0.0)
        assertEquals(24_000.0, framesPerStep(sr, 60, 2), 0.0)
        assertEquals(41_142.857, framesPerStep(sr, 70, 1), 0.001)
        assertEquals(6_000.0, framesPerStep(sr, 120, 4), 0.0)
    }

    @Test
    fun metronomeBeatClockKeepsTheFractionalPeriod() {
        // The shared metronome used to round each beat down to whole frames, so its clicks ran fast.
        val clock = BeatClock(sr)
        val beats = ArrayList<Long>()
        var frame = 0L
        while (beats.size < 71) {
            if (clock.tick(frame, 70)) beats += frame
            frame++
        }
        val exact = sr * 60.0 / 70
        beats.forEachIndexed { i, f -> assertTrue("beat $i at $f", f - i * exact in -1e-3..1.0) }
        // Beat 70 lands on 60.000 s, not 59 frames early.
        assertEquals(60L * sr, beats[70])
    }

    @Test
    fun metronomeBeatClockAppliesTempoChangesAtOnce() {
        val clock = BeatClock(sr)
        assertTrue(clock.tick(0, 60))
        for (f in 1 until 10_000) assertFalse(clock.tick(f.toLong(), 60))
        // A jump to a tempo whose next beat is already due starts the beat now, once.
        assertTrue(clock.tick(10_000, 300))
        assertFalse(clock.tick(10_001, 300))
        assertEquals(9_600L, clock.periodFrames(300))
    }

    // ---- Engine lifecycle --------------------------------------------------------------------------------------

    @Test
    fun engineRunsTheMinuteAndReportsTheChangesOnce() {
        val sinks = FakeSinks()
        val engine = PracticeEngine(sr, sinks)
        val done = CountDownLatch(1)
        val changes = AtomicLong(-1)
        val calls = AtomicInteger()
        engine.start(ChordChangeScript(2, sounds, sr), 200, onFinished = {
            changes.set(it.activeSteps)
            calls.incrementAndGet()
            done.countDown()
        })
        assertTrue(done.await(20, TimeUnit.SECONDS))
        assertEquals(200L, changes.get())
        assertTrue(waitUntil { !engine.isRunning })
        assertTrue(sinks.made.single().released)
        Thread.sleep(50)
        assertEquals(1, calls.get())
        assertNull(engine.playhead())
    }

    @Test
    fun stopSilencesAtOnceAndReleasesTheStream() {
        val sinks = FakeSinks { FakeSink(writeDelayMs = 5) }
        val engine = PracticeEngine(sr, sinks)
        val finished = AtomicInteger()
        engine.start(ChordChangeScript(2, sounds, sr), 60, onFinished = { finished.incrementAndGet() })
        assertTrue(waitUntil { engine.playhead() != null })
        assertTrue(engine.isRunning)
        val t0 = System.nanoTime()
        engine.stop()
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue("stop took $tookMs ms", tookMs < 500)
        val sink = sinks.made.single()
        assertTrue(sink.released)
        assertFalse(engine.isRunning)
        assertNull(engine.playhead())
        val writes = sink.writes.get()
        Thread.sleep(60)
        assertEquals("no writes after stop", writes, sink.writes.get())
        assertEquals(0, finished.get())
        // Stopping again is harmless.
        engine.stop()
    }

    @Test
    fun startingAgainReplacesThePreviousStream() {
        val sinks = FakeSinks { FakeSink(writeDelayMs = 5) }
        val engine = PracticeEngine(sr, sinks)
        val firstFinished = AtomicInteger()
        engine.start(ChordChangeScript(2, sounds, sr), 60, onFinished = { firstFinished.incrementAndGet() })
        assertTrue(waitUntil { engine.playhead() != null })
        engine.start(ChordChangeScript(3, sounds, sr), 90)
        assertTrue(sinks.made[0].released)
        assertTrue(waitUntil { engine.playhead() != null })
        assertTrue(engine.isRunning)
        assertEquals(90, engine.bpm)
        engine.bpm = 100
        assertEquals(100, engine.bpm)
        engine.stop()
        assertTrue(sinks.made.all { it.released })
        assertEquals(0, firstFinished.get())
    }

    @Test
    fun aFailingStreamIsReportedAndReleased() {
        val sinks = FakeSinks { FakeSink(failAfterWrites = 3) }
        val engine = PracticeEngine(sr, sinks)
        val failed = CountDownLatch(1)
        engine.start(ChordChangeScript(2, sounds, sr), 60, onFailure = { failed.countDown() })
        assertTrue(failed.await(5, TimeUnit.SECONDS))
        assertTrue(waitUntil { !engine.isRunning })
        assertTrue(sinks.made.single().released)
    }

    @Test
    fun aDeviceThatRefusesTheStreamIsAFailureNotACrash() {
        val engine = PracticeEngine(sr) { throw IllegalStateException("no audio") }
        val failed = CountDownLatch(1)
        engine.start(ChordChangeScript(2, sounds, sr), 60, onFailure = { failed.countDown() })
        assertTrue(failed.await(5, TimeUnit.SECONDS))
        assertTrue(waitUntil { !engine.isRunning })
    }

    @Test
    fun aCallbackMayStopTheEngineWithoutDeadlock() {
        val engine = PracticeEngine(sr, FakeSinks())
        val done = CountDownLatch(1)
        engine.start(ChordChangeScript(2, sounds, sr, seconds = 1), 240, onFinished = {
            engine.stop()
            done.countDown()
        })
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertFalse(engine.isRunning)
    }

    @Test
    fun openEndedScriptsKeepPlayingUntilStopped() {
        val loop = object : StepScript {
            override val stepsPerBeat = 2
            override val countInSteps = 0
            override val activeFrames: Long? = null
            override fun cue(step: Long) = StepCue(listOf(sounds.beat to 1f))
        }
        val r = StepRenderer(sr, loop, 120)
        r.renderSeconds(30.0)
        assertFalse(r.finished)
        assertNull(r.endFrame)
        assertEquals(0L, r.activeStartFrame)
        // 8th notes at 120 BPM: 4 steps a second.
        assertEquals(120L, r.activeSteps)
    }

    private companion object {
        val Four = listOf("C", "G", "D", "Em")
    }
}
