package com.celestiallemon.tuner

import com.celestiallemon.tuner.playalong.StrumDir
import com.celestiallemon.tuner.practice.PracticePlayhead
import com.celestiallemon.tuner.practice.PracticeSampleRate
import com.celestiallemon.tuner.practice.PracticeSounds
import com.celestiallemon.tuner.practice.StarterPatterns
import com.celestiallemon.tuner.practice.StepRenderer
import com.celestiallemon.tuner.practice.StrumGrid
import com.celestiallemon.tuner.practice.StrumLive
import com.celestiallemon.tuner.practice.StrumScript
import com.celestiallemon.tuner.practice.Subdivision
import com.celestiallemon.tuner.practice.alternating
import com.celestiallemon.tuner.practice.cleared
import com.celestiallemon.tuner.practice.cycle
import com.celestiallemon.tuner.practice.defaultPatternName
import com.celestiallemon.tuner.practice.newStrumGrid
import com.celestiallemon.tuner.practice.parseStrokes
import com.celestiallemon.tuner.practice.strumFrame
import com.celestiallemon.tuner.practice.strumSlotForStep
import com.celestiallemon.tuner.practice.withBeats
import com.celestiallemon.tuner.practice.withSubdivision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToLong

/** The strumming pattern model, its sounds and how they are scheduled against the playhead. No device needed. */
class StrummingModelTest {
    private val sr = PracticeSampleRate
    private val sounds = PracticeSounds(sr)

    private fun grid(code: String, beats: Int = 4, sub: Subdivision = Subdivision.Eighth) = StrumGrid(null, "", beats, sub, parseStrokes(code)!!)

    // ---- Editing ----------------------------------------------------------------------------------------------

    @Test
    fun eighthGridCountsOneAndTwoAnd() {
        val g = newStrumGrid()
        assertEquals(8, g.stepCount)
        assertEquals(listOf("1", "&", "2", "&", "3", "&", "4", "&"), (0 until 8).map(g::label))
        assertEquals(listOf(true, false, true, false, true, false, true, false), (0 until 8).map(g::isOnBeat))
        assertEquals("D-DU-UDU", g.strokeCode())
    }

    @Test
    fun sixteenthGridCountsOneEAndA() {
        val g = grid("----------------", sub = Subdivision.Sixteenth)
        assertEquals(listOf("1", "e", "&", "a", "2", "e", "&", "a"), (0 until 8).map(g::label))
        assertEquals(listOf("3", "e", "&", "a", "4", "e", "&", "a"), (8 until 16).map(g::label))
        val three = grid("------", beats = 3)
        assertEquals(listOf("1", "&", "2", "&", "3", "&"), (0 until 6).map(three::label))
    }

    @Test
    fun oneTapCyclesTheNaturalStrokeFirst() {
        var g = grid("--------")
        // On a beat: rest -> down -> up -> rest.
        g = g.cycle(0); assertEquals(StrumDir.Down, g.strokes[0])
        g = g.cycle(0); assertEquals(StrumDir.Up, g.strokes[0])
        g = g.cycle(0); assertEquals(StrumDir.Rest, g.strokes[0])
        // On an "&": rest -> up -> down -> rest.
        g = g.cycle(1); assertEquals(StrumDir.Up, g.strokes[1])
        g = g.cycle(1); assertEquals(StrumDir.Down, g.strokes[1])
        g = g.cycle(1); assertEquals(StrumDir.Rest, g.strokes[1])
        // Out of range does nothing.
        assertSame(g, g.cycle(99))
        // Sixteenths: up first on "e" and "a", down first on "&".
        val s = grid("----------------", sub = Subdivision.Sixteenth)
        assertEquals("-UDU------------", s.cycle(1).cycle(2).cycle(3).strokeCode())
    }

    @Test
    fun changingSubdivisionKeepsEveryStrokeThatStillHasASlot() {
        val folk = grid("D-DU-UDU")
        val sixteenths = folk.withSubdivision(Subdivision.Sixteenth)
        assertEquals("D---D-U---U-D-U-", sixteenths.strokeCode())
        assertEquals(folk.strokes, sixteenths.withSubdivision(Subdivision.Eighth).strokes)
        // Going down to 8ths drops the e and a slots.
        val busy = grid("DUDUDUDUDUDUDUDU", sub = Subdivision.Sixteenth)
        assertEquals("DDDDDDDD", busy.withSubdivision(Subdivision.Eighth).strokeCode())
        assertSame(folk, folk.withSubdivision(Subdivision.Eighth))
    }

    @Test
    fun barLengthCutsOrPadsWithRests() {
        val folk = grid("D-DU-UDU")
        assertEquals("D-DU-U", folk.withBeats(3).strokeCode())
        assertEquals("D-DU-U--", folk.withBeats(3).withBeats(4).strokeCode())
        assertEquals("D-DU", folk.withBeats(2).strokeCode())
    }

    @Test
    fun clearAndAlternateAreOneTapResets() {
        val folk = grid("D-DU-UDU")
        assertTrue(folk.cleared().isSilent)
        assertEquals("DUDUDUDU", folk.alternating().strokeCode())
        // In 16ths the hand still goes down-up: down on 1 and &, up on e and a.
        assertEquals("DUDUDUDUDUDUDUDU", folk.withSubdivision(Subdivision.Sixteenth).alternating().strokeCode())
    }

    @Test
    fun startersAreValidAndNamesNeedNoTyping() {
        for (p in StarterPatterns) {
            assertTrue(p.isStarter)
            assertFalse(p.isSilent)
            assertEquals(p.beats * p.stepsPerBeat, p.stepCount)
        }
        assertEquals("Pattern 1", defaultPatternName(emptyList()))
        assertEquals("Pattern 3", defaultPatternName(listOf("Mine", "Campfire")))
        assertEquals("Pattern 3", defaultPatternName(listOf("Pattern 2", "pattern 1")))
        assertNull(parseStrokes("D-Z"))
    }

    // ---- Sounds -----------------------------------------------------------------------------------------------

    @Test
    fun downAndUpStrokesSoundDifferent() {
        val down = sounds.downStroke
        val up = sounds.upStroke
        assertTrue(down.isNotEmpty() && up.isNotEmpty())
        // Neither clips, and the downstroke is the stronger one.
        assertTrue(down.peak(0, down.size) <= 1f && up.peak(0, up.size) <= 1f)
        assertTrue(energy(down, 0, sr / 5) > energy(up, 0, sr / 5))
        // The upstroke is brighter: more zero crossings in its attack.
        assertTrue(zeroCrossings(up, 0, sr / 20) > zeroCrossings(down, 0, sr / 20))
        // The downstroke starts on the low E with a soft pick; an upstroke starts on the high e with a bright one. In
        // the first 6 ms (before the next string comes in) that is clearly audible as a darker attack.
        val window = (sr * 0.006).toInt()
        assertTrue(zeroCrossings(up, 0, window) > zeroCrossings(down, 0, window) * 1.3)
        // And the downstroke carries a lot more energy.
        assertTrue(energy(down, 0, sr / 5) > energy(up, 0, sr / 5) * 2)
        // The sounds are generated the same way every time.
        val again = PracticeSounds(sr)
        assertTrue(down.contentEquals(again.downStroke))
        assertTrue(up.contentEquals(again.upStroke))
    }

    private fun energy(x: FloatArray, from: Int, to: Int) = (from until to).sumOf { (x[it] * x[it]).toDouble() }
    private fun zeroCrossings(x: FloatArray, from: Int, to: Int) = (from + 1 until to).count { (x[it - 1] < 0f) != (x[it] < 0f) }

    // ---- Scheduling -------------------------------------------------------------------------------------------

    @Test
    fun scriptPlaysDownUpAndRestsAndChokesOnRests() {
        val live = StrumLive(grid("D-DU-UDU"), click = false, strums = true, strumGain = 1f)
        val script = StrumScript(live, sounds, countIn = false)
        assertEquals(2, script.stepsPerBeat)
        assertEquals(0, script.countInSteps)
        val cues = (0L until 16L).map(script::cue)
        val expected = "D-DU-UDUD-DU-UDU"
        cues.forEachIndexed { i, cue ->
            when (expected[i]) {
                'D' -> assertSame(sounds.downStroke, cue.voices.single().first)
                'U' -> assertSame(sounds.upStroke, cue.voices.single().first)
                else -> {
                    assertTrue(cue.voices.isEmpty())
                    assertTrue("a rest mutes the strings", cue.choke)
                }
            }
        }
    }

    @Test
    fun practiceCountsInOneBarOfClicksThenClicksEveryBeat() {
        val live = StrumLive(grid("D-DU-UDU"), click = true, strums = true, strumGain = 0.5f)
        val script = StrumScript(live, sounds, countIn = true)
        assertEquals(8, script.countInSteps)
        // Count-in: a click on each beat, nothing on the "&"s.
        assertSame(sounds.countInFirst, script.cue(0).voices.single().first)
        assertTrue(script.cue(1).voices.isEmpty())
        assertSame(sounds.countIn, script.cue(2).voices.single().first)
        // Then: accented click on 1 plus the guide strum at the guide volume.
        val one = script.cue(8)
        assertSame(sounds.accent, one.voices[0].first)
        assertSame(sounds.downStroke, one.voices[1].first)
        assertEquals(0.5f, one.voices[1].second)
        assertSame(sounds.beat, script.cue(10).voices[0].first)
        // Guide off: clicks only. Click off too: silence.
        live.strums = false
        assertEquals(listOf(sounds.accent), script.cue(8).voices.map { it.first })
        live.click = false
        assertTrue(script.cue(8).voices.isEmpty())
        assertNull(strumSlotForStep(7, 8, 8))
        assertEquals(0, strumSlotForStep(8, 8, 8))
        assertEquals(7, strumSlotForStep(23, 8, 8))
    }

    @Test
    fun audibleStrokesAndThePlayheadLandOnTheSameFrames() {
        val g = grid("D-DU-UDU")
        val bpm = 96
        val live = StrumLive(g, click = false, strums = true, strumGain = 1f)
        val r = StepRenderer(sr, StrumScript(live, sounds, countIn = true), bpm)
        val audio = r.renderSeconds(8.0)
        val step = sr * 60.0 / bpm / 2
        val marks = r.marks()
        for (m in marks) {
            // Steps are exactly an 8th note apart, at the displayed tempo.
            assertEquals((m.step * step).roundToLong(), m.frame)
            assertEquals(bpm, m.bpm)
            val slot = strumSlotForStep(m.step, 8, 8) ?: continue
            val f = m.frame.toInt()
            // The playhead at that frame shows exactly the slot that sounds there.
            val at = strumFrame(PracticePlayhead(m.frame, r.markAt(m.frame), r.activeStartFrame, r.endFrame, sr), g, 8)
            assertEquals(slot, at.slot)
            val before = strumFrame(PracticePlayhead(m.frame - 1, r.markAt(m.frame - 1), r.activeStartFrame, r.endFrame, sr), g, 8)
            assertEquals(strumSlotForStep(m.step - 1, 8, 8), before.slot)
            if (g.strokes[slot] != StrumDir.Rest) {
                // A stroke starts right on its step.
                assertTrue("stroke at step ${m.step}", audio.peak(f, f + 40) > 0.05f)
            }
        }
    }

    @Test
    fun restsAreHeardAsSilence() {
        // One downstroke and seven rests: the strings are muted on the "&" after it.
        val g = grid("D-------")
        val live = StrumLive(g, click = false, strums = true, strumGain = 1f)
        val r = StepRenderer(sr, StrumScript(live, sounds, countIn = false), 120)
        val audio = r.renderSeconds(2.5)
        val step = (sr * 60.0 / 120 / 2).toInt()
        assertTrue(audio.peak(0, step) > 0.2f)
        assertEquals(0f, audio.peak(step + StepRenderer.FadeFrames, 8 * step), 0f)
        // And the next bar strums again.
        assertTrue(audio.peak(8 * step, 8 * step + 200) > 0.05f)
    }

    @Test
    fun editsWhilePlayingApplyOnTheNextStep() {
        val live = StrumLive(grid("DDDDDDDD"), click = false, strums = true, strumGain = 1f)
        val script = StrumScript(live, sounds, countIn = false)
        assertSame(sounds.downStroke, script.cue(1).voices.single().first)
        live.grid = grid("DUDUDUDU")
        assertSame(sounds.upStroke, script.cue(1).voices.single().first)
        // A grid of another shape can't be swapped in under a running script; it keeps the shape it started with.
        live.grid = grid("DUDUDU", beats = 3)
        assertSame(sounds.downStroke, script.cue(1).voices.single().first)
    }

    @Test
    fun sixteenthsRunTwiceAsFastAsEighths() {
        val g = grid("DUDUDUDUDUDUDUDU", sub = Subdivision.Sixteenth)
        val r = StepRenderer(sr, StrumScript(StrumLive(g, true, true, 1f), sounds, countIn = false), 60)
        r.renderSeconds(8.0)
        // 4 steps a beat at 60 BPM: 4 a second, twice as many as 8ths.
        assertEquals(32L, r.activeSteps)
        val m = r.marks()
        assertTrue(m.zipWithNext().all { (a, b) -> abs((b.frame - a.frame) - sr / 4.0) <= 1.0 })
        // The bar count follows the 16-step bar.
        val frame = strumFrame(PracticePlayhead(m.last().frame, m.last(), 0L, null, sr), g, 0)
        assertEquals(15, frame.slot)
        assertEquals(2L, frame.bar)
    }
}
