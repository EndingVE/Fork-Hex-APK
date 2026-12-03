package ly.anoma.hex.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpringTest {
    private fun run(spring: Spring, totalMs: Float, stepMs: Float): Spring {
        var t = 0f
        while (t < totalMs) { spring.advance(stepMs); t += stepMs }
        return spring
    }

    @Test fun startsSettledAtItsInitialValue() {
        val s = Spring(initial = 0.4f)
        assertEquals(0.4f, s.value, 0f)
        assertTrue(s.settled)
    }

    @Test fun movesToItsTargetAndSettlesThere() {
        val s = Spring()
        s.target = 1f
        assertFalse(s.settled)
        run(s, 1500f, 16.7f)
        assertEquals(1f, s.value, 0f)
        assertTrue(s.settled)
    }

    @Test fun overshootsALittleButNeverFar() {
        val s = Spring()
        s.target = 1f
        var peak = 0f
        repeat(120) { s.advance(8f); peak = maxOf(peak, s.value) }
        assertTrue("peak $peak", peak > 1.01f)
        assertTrue("peak $peak", peak < 1.12f)
    }

    @Test fun isNotLinear() {
        val s = Spring()
        s.target = 1f
        s.advance(16.7f)
        val early = s.value
        assertTrue("starts slowly, early=$early", early < 0.1f)
        run(s, 100f, 16.7f)
        assertTrue("then speeds up", s.value > 0.3f)
    }

    @Test fun framesOfDifferentLengthAgree() {
        fun at300(step: Float) = Spring().also { it.target = 1f; run(it, 300f, step) }.value
        val a = at300(16.7f); val b = at300(8.3f); val c = at300(33f)
        assertEquals(a, b, 0.02f)
        assertEquals(a, c, 0.04f)
    }

    @Test fun aStalledFrameDoesNotBlowUp() {
        val s = Spring()
        s.target = 1f
        s.advance(5000f)
        assertTrue(s.value.isFinite())
        assertTrue(s.value in 0f..1.2f)
    }

    @Test fun retargetingKeepsVelocityForAContinuousMotion() {
        val s = Spring()
        s.target = 1f
        run(s, 80f, 8f)
        val v = s.velocity
        assertTrue(v > 0f)
        s.target = 0f
        s.advance(1f)
        assertTrue("momentum carries on for a moment", s.velocity > 0f || s.value > 0.05f)
    }

    @Test fun snapJumpsAndStops() {
        val s = Spring()
        s.target = 1f
        s.advance(30f)
        s.snap(0f)
        assertEquals(0f, s.value, 0f)
        assertEquals(0f, s.velocity, 0f)
        assertEquals(0f, s.target, 0f)
        assertTrue(s.settled)
    }

    @Test fun tweenEasesOutToItsEndInExactlyItsDuration() {
        val t = Tween(250f)
        t.start(0f, 1f)
        t.advance(125f)
        assertTrue("ease-out is past halfway at half time", t.value > 0.5f)
        t.advance(125f)
        assertEquals(1f, t.value, 0f)
        assertTrue(t.done)
    }

    @Test fun tweenRestartsFromTheCurrentValue() {
        val t = Tween(200f)
        t.start(0f, 1f)
        t.advance(100f)
        val mid = t.value
        t.start(t.value, 0f)
        assertEquals(mid, t.value, 1e-6f)
        t.advance(200f)
        assertEquals(0f, t.value, 0f)
    }
}
