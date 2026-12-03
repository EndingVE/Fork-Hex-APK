package ly.anoma.hex.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveAndSpinnerTest {
    @Test fun startsEmpty() {
        val w = WaveHistory(8, stepMs = 50f)
        assertTrue((0 until 8).all { w.bar(it) == 0f })
        assertEquals(0f, w.phase, 0f)
    }

    @Test fun pushesOneBarPerStepAndShiftsTheOthersLeft() {
        val w = WaveHistory(4, stepMs = 50f)
        assertEquals(1, w.advance(50f, 0.5f))
        assertEquals(0.5f, w.bar(3), 0f)
        assertEquals(1, w.advance(50f, 0.8f))
        assertEquals(0.8f, w.bar(3), 0f)
        assertEquals(0.5f, w.bar(2), 0f)
        assertEquals(0f, w.bar(1), 0f)
    }

    @Test fun phaseIsTheFractionOfTheNextStep() {
        val w = WaveHistory(4, stepMs = 50f)
        w.advance(20f, 1f)
        assertEquals(0.4f, w.phase, 1e-4f)
        w.advance(40f, 1f)
        assertEquals(0.2f, w.phase, 1e-4f)
    }

    @Test fun sixtyFramesAMinuteNeverSkipsOrStutters() {
        val w = WaveHistory(40, stepMs = 50f)
        var pushes = 0
        repeat(600) { pushes += w.advance(16.667f, 0.3f) }
        assertEquals(200, pushes)
    }

    @Test fun aLongStallPushesAtMostOneFullScreen() {
        val w = WaveHistory(6, stepMs = 50f)
        assertEquals(6, w.advance(10_000f, 0.9f))
        assertTrue(w.phase in 0f..1f)
    }

    @Test fun clearEmptiesIt() {
        val w = WaveHistory(4, stepMs = 50f)
        w.advance(200f, 0.7f)
        w.clear()
        assertTrue((0 until 4).all { w.bar(it) == 0f })
        assertEquals(0f, w.phase, 0f)
    }

    @Test fun edgeFadeIsFullInTheMiddleAndFadesAtBothEnds() {
        assertEquals(1f, WaveShape.edgeFade(0.5f), 1e-6f)
        assertTrue(WaveShape.edgeFade(0f) < 0.3f)
        assertTrue(WaveShape.edgeFade(1f) < 0.3f)
        assertTrue(WaveShape.edgeFade(0.1f) < WaveShape.edgeFade(0.3f))
        assertTrue(WaveShape.edgeFade(0.9f) < WaveShape.edgeFade(0.7f))
        for (i in 0..100) assertTrue(WaveShape.edgeFade(i / 100f) in 0f..1f)
    }

    @Test fun barHeightKeepsADotInSilenceAndBreathesOnlyThere() {
        val still = WaveShape.height(level = 0f, breath = 0f, max = 20f, dot = 2f)
        val inhale = WaveShape.height(level = 0f, breath = 1f, max = 20f, dot = 2f)
        assertEquals(2f, still, 1e-6f)
        assertTrue(inhale > still && inhale < 5f)
        val loud = WaveShape.height(level = 1f, breath = 1f, max = 20f, dot = 2f)
        assertEquals(20f, loud, 1e-4f)
        assertTrue(WaveShape.height(0.5f, 0f, 20f, 2f) > WaveShape.height(0.2f, 0f, 20f, 2f))
    }

    @Test fun spinnerSweepStaysBetweenItsBoundsAndRepeats() {
        var lo = 1f; var hi = 0f
        var t = 0f
        while (t < SpinnerArc.PERIOD_MS) { val s = SpinnerArc.sweep(t); lo = minOf(lo, s); hi = maxOf(hi, s); t += 5f }
        assertEquals(SpinnerArc.MIN_SWEEP, lo, 0.01f)
        assertEquals(SpinnerArc.MAX_SWEEP, hi, 0.01f)
        assertEquals(SpinnerArc.sweep(123f), SpinnerArc.sweep(123f + SpinnerArc.PERIOD_MS), 1e-4f)
    }

    @Test fun spinnerChangesLengthWithoutJumps() {
        var t = 0f
        while (t < 3000f) {
            assertTrue("sweep jump at $t", Math.abs(SpinnerArc.sweep(t + 1f) - SpinnerArc.sweep(t)) < 0.004f)
            t += 1f
        }
    }

    @Test fun spinnerTurnsForwardAndKeepsTurning() {
        var last = SpinnerArc.rotation(0f)
        var total = 0f
        var t = 5f
        while (t < 2000f) {
            val r = SpinnerArc.rotation(t)
            var d = r - last
            if (d < -180f) d += 360f
            assertTrue("never backwards at $t", d > 0f)
            total += d; last = r; t += 5f
        }
        assertTrue("about two turns in two seconds, was $total", total > 600f)
    }
}
