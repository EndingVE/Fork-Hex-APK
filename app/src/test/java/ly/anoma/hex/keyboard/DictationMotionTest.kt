package ly.anoma.hex.keyboard

import ly.anoma.hex.speech.SpeechPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationFlowTest {
    private fun flow() = DictationFlow()

    @Test fun startsOnTheMic() = assertEquals(DictationStage.Mic, flow().stage)

    @Test fun openingAndListeningAreTheRecordingStage() {
        val f = flow()
        f.phase(SpeechPhase.Opening); assertEquals(DictationStage.Recording, f.stage)
        f.phase(SpeechPhase.Listening); assertEquals(DictationStage.Recording, f.stage)
    }

    @Test fun finishingGoesToTranscribing() {
        val f = flow()
        f.phase(SpeechPhase.Listening); f.phase(SpeechPhase.Transcribing)
        assertEquals(DictationStage.Transcribing, f.stage)
    }

    @Test fun anInsertedResultShowsDoneThenReturnsToTheMic() {
        val f = flow()
        f.phase(SpeechPhase.Listening); f.phase(SpeechPhase.Transcribing)
        f.phase(SpeechPhase.Idle)          // the recogniser publishes idle, then inserts
        assertEquals("still the spinner while it waits for the insert", DictationStage.Transcribing, f.stage)
        f.done()
        assertEquals(DictationStage.Done, f.stage)
        f.advance(DictationFlow.DONE_HOLD_MS - 10f)
        assertEquals(DictationStage.Done, f.stage)
        f.advance(20f)
        assertEquals(DictationStage.Mic, f.stage)
    }

    @Test fun anEmptyOrFailedResultGoesBackToTheMicWithoutACheck() {
        val f = flow()
        f.phase(SpeechPhase.Listening); f.phase(SpeechPhase.Transcribing); f.phase(SpeechPhase.Idle)
        f.advance(DictationFlow.GRACE_MS + 1f)
        assertEquals(DictationStage.Mic, f.stage)
    }

    @Test fun cancellingWhileListeningGoesStraightBack() {
        val f = flow()
        f.phase(SpeechPhase.Listening); f.phase(SpeechPhase.Idle)
        assertEquals(DictationStage.Mic, f.stage)
    }

    @Test fun cancellingWhileTranscribingShowsNoCheck() {
        val f = flow()
        f.phase(SpeechPhase.Listening); f.phase(SpeechPhase.Transcribing); f.phase(SpeechPhase.Idle)
        f.advance(DictationFlow.GRACE_MS + 1f)
        f.done() // a late insert after the grace is ignored
        assertEquals(DictationStage.Mic, f.stage)
    }

    @Test fun doneIsIgnoredWhenNothingWasTranscribing() {
        val f = flow()
        f.done(); assertEquals(DictationStage.Mic, f.stage)
        f.phase(SpeechPhase.Listening); f.done(); assertEquals(DictationStage.Recording, f.stage)
    }

    @Test fun aNewRecordingInterruptsTheCheck() {
        val f = flow()
        f.phase(SpeechPhase.Listening); f.phase(SpeechPhase.Transcribing); f.phase(SpeechPhase.Idle); f.done()
        f.phase(SpeechPhase.Opening)
        assertEquals(DictationStage.Recording, f.stage)
        f.advance(5000f)
        assertEquals(DictationStage.Recording, f.stage)
    }
}

class DictationMotionTest {
    private fun run(m: DictationMotion, ms: Float, frame: Float = 16.667f, level: Float = 0f): Int {
        var t = 0f; var frames = 0
        while (t < ms) { if (level > 0f) m.level(level); m.advance(frame); t += frame; frames++ }
        return frames
    }

    @Test fun restsOnTheMicAndAsksForNoFrames() {
        val m = DictationMotion()
        assertEquals(1f, m.mic, 0f)
        assertEquals(0f, m.arc, 0f); assertEquals(0f, m.check, 0f); assertEquals(0f, m.wave, 0f)
        assertFalse("nothing moves, so no frames are needed", m.advance(16.7f))
    }

    @Test fun recordingMorphsTheMicIntoTheRingAndTheWave() {
        val m = DictationMotion()
        m.phase(SpeechPhase.Listening)
        assertTrue(m.advance(16.7f))
        run(m, 1200f)
        assertEquals(0f, m.mic, 0.01f); assertEquals(1f, m.arc, 0.01f); assertEquals(1f, m.wave, 0.01f)
        assertTrue("keeps asking for frames while recording", m.advance(16.7f))
    }

    @Test fun transcribingCollapsesTheRingIntoAShortTurningArc() {
        val m = DictationMotion()
        m.phase(SpeechPhase.Listening); run(m, 1000f)
        m.phase(SpeechPhase.Transcribing); run(m, 900f)
        assertEquals(0f, m.wave, 0.01f)
        assertTrue("arc ${m.arc}", m.arc in 0.05f..0.8f)
        val a = m.spin; run(m, 100f); assertTrue(m.spin != a)
    }

    @Test fun theArcChangesLengthWhileItSpins() {
        val m = DictationMotion()
        m.phase(SpeechPhase.Transcribing); run(m, 400f)
        var lo = 1f; var hi = 0f
        repeat(120) { m.advance(16.667f); lo = minOf(lo, m.arc); hi = maxOf(hi, m.arc) }
        assertTrue("arc length varies: $lo..$hi", hi - lo > 0.25f)
    }

    @Test fun doneDrawsTheCheckThenGivesTheMicBack() {
        val m = DictationMotion()
        m.phase(SpeechPhase.Listening); run(m, 800f)
        m.phase(SpeechPhase.Transcribing); run(m, 600f)
        m.phase(SpeechPhase.Idle); m.done()
        run(m, 300f)
        assertEquals(1f, m.check, 0.02f)
        assertEquals(0f, m.arc, 0.05f)
        run(m, DictationFlow.DONE_HOLD_MS + 600f)
        assertEquals(1f, m.mic, 0.02f); assertEquals(0f, m.check, 0.02f)
        assertFalse(m.advance(16.7f))
    }

    @Test fun theCheckDrawsInAboutTwoHundredFiftyMilliseconds() {
        val m = DictationMotion()
        m.phase(SpeechPhase.Transcribing); run(m, 500f)
        m.phase(SpeechPhase.Idle); m.done()
        run(m, 100f)
        assertTrue("under way at 100 ms: ${m.check}", m.check in 0.3f..0.95f)
        run(m, 170f)
        assertEquals(1f, m.check, 0.01f)
    }

    @Test fun noChannelJumpsBetweenFramesThroughTheWholeSequence() {
        val m = DictationMotion()
        var prev = floatArrayOf(m.mic, m.arc, m.check, m.wave)
        var worst = 0f
        fun frame(level: Float = 0f) {
            if (level > 0f) m.level(level)
            m.advance(16.667f)
            val now = floatArrayOf(m.mic, m.arc, m.check, m.wave)
            for (i in now.indices) worst = maxOf(worst, Math.abs(now[i] - prev[i]))
            prev = now
        }
        m.phase(SpeechPhase.Opening); repeat(30) { frame() }
        m.phase(SpeechPhase.Listening); repeat(90) { frame(0.5f) }
        m.phase(SpeechPhase.Transcribing); repeat(90) { frame() }
        m.phase(SpeechPhase.Idle); m.done(); repeat(120) { frame() }
        assertTrue("largest single-frame change $worst", worst < 0.2f)
    }

    @Test fun theWaveFollowsTheRealAmplitudeAndRestsWhenQuiet() {
        val m = DictationMotion()
        m.phase(SpeechPhase.Listening); run(m, 600f)
        assertTrue(m.quiet)
        run(m, 800f, level = 0.2f)
        assertFalse(m.quiet)
        assertTrue("smoothed level ${m.smoothLevel}", m.smoothLevel > 0.5f)
        var any = false
        for (i in 0 until m.bars.size) if (m.bars.bar(i) > 0.3f) any = true
        assertTrue(any)
    }

    @Test fun theWaveBreathesInSilenceOnly() {
        val m = DictationMotion()
        m.phase(SpeechPhase.Listening)
        var lo = 1f; var hi = 0f
        repeat(220) { m.advance(16.667f); lo = minOf(lo, m.breath); hi = maxOf(hi, m.breath) }
        assertTrue("breathes between $lo and $hi", hi - lo > 0.8f)
        val idle = DictationMotion()
        repeat(60) { idle.advance(16.667f) }
        assertEquals(0f, idle.breath, 0f)
    }

    @Test fun reducedMotionFadesWithNoOvershootOrBreath() {
        val m = DictationMotion(reduced = true)
        m.phase(SpeechPhase.Listening)
        var prevMic = m.mic; var prevWave = m.wave
        var t = 0f
        while (t < 200f) {
            m.advance(16.667f); t += 16.667f
            assertTrue(m.mic <= prevMic + 1e-6f); assertTrue(m.wave >= prevWave - 1e-6f)
            assertTrue(m.arc <= 1f && m.wave <= 1f && m.mic >= 0f)
            assertEquals(0f, m.breath, 0f)
            prevMic = m.mic; prevWave = m.wave
        }
        assertEquals("a plain fade takes about 120 ms", 1f, m.wave, 0.01f)
        assertEquals(0f, m.mic, 0.01f)
    }

    @Test fun reducedMotionKeepsTheSpinnerAtOneLength() {
        val m = DictationMotion(reduced = true)
        m.phase(SpeechPhase.Transcribing); run(m, 400f)
        val a = m.arc
        repeat(90) { m.advance(16.667f); assertEquals(a, m.arc, 1e-4f) }
    }

    @Test fun theStripStaysTheRecordingBarThroughTranscribingAndLeavesOnDone() {
        val m = DictationMotion()
        assertEquals(0f, m.strip, 0f)
        m.phase(SpeechPhase.Listening); run(m, 800f)
        assertEquals(1f, m.strip, 0.01f)
        m.phase(SpeechPhase.Transcribing); run(m, 900f)
        assertEquals("cancel stays while transcribing", 1f, m.strip, 0.01f)
        m.phase(SpeechPhase.Idle); m.done(); run(m, 900f)
        assertEquals(0f, m.strip, 0.01f)
    }

    @Test fun theBarsOnlyScrollWhileThereIsAWave() {
        val m = DictationMotion()
        m.phase(SpeechPhase.Listening); run(m, 400f, level = 0.3f)
        m.phase(SpeechPhase.Transcribing); run(m, 1500f)
        for (i in 0 until m.bars.size) assertEquals(0f, m.bars.bar(i), 1e-6f)
    }

    @Test fun structuringContinuesTheTranscribingSpinnerWithoutResetting() {
        val m = DictationMotion()
        var prev = floatArrayOf(m.mic, m.arc, m.check, m.wave)
        var worst = 0f
        fun frame(level: Float = 0f) {
            if (level > 0f) m.level(level)
            m.advance(16.667f)
            val now = floatArrayOf(m.mic, m.arc, m.check, m.wave)
            for (i in now.indices) worst = maxOf(worst, Math.abs(now[i] - prev[i]))
            prev = now
        }
        m.phase(SpeechPhase.Listening); repeat(60) { frame(0.4f) }
        m.phase(SpeechPhase.Transcribing); repeat(30) { frame() }
        val spinBefore = m.spin
        m.phase(SpeechPhase.Structuring)
        assertEquals(DictationStage.Transcribing, m.stage)
        repeat(30) { frame() }
        assertTrue(m.spin != spinBefore)
        m.phase(SpeechPhase.Idle); m.done(); repeat(20) { frame() }
        assertEquals(1f, m.check, 0.02f)
        repeat(75) { frame() }
        assertEquals(1f, m.mic, 0.02f)
        assertTrue("largest single-frame change $worst", worst < 0.2f)
    }
}
