package ly.anoma.hex.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AmplitudeTest {
    private fun feedFor(s: AmplitudeSmoother, rms: Float, totalMs: Float, frameMs: Float = 16.7f) {
        var t = 0f; var sinceFeed = 1000f
        while (t < totalMs) {
            if (sinceFeed >= 40f) { s.feed(rms); sinceFeed = 0f }
            s.advance(frameMs); t += frameMs; sinceFeed += frameMs
        }
    }

    @Test fun silenceIsQuietAndZero() {
        val s = AmplitudeSmoother()
        feedFor(s, 0f, 500f)
        assertEquals(0f, s.level, 1e-6f)
        assertTrue(s.quiet)
    }

    @Test fun belowTheNoiseGateCountsAsSilence() {
        assertEquals(0f, AmplitudeSmoother.shape(0.002f), 0f)
        assertTrue(AmplitudeSmoother.shape(0.02f) > 0f)
    }

    @Test fun shapeIsCompressedAndClamped() {
        assertTrue(AmplitudeSmoother.shape(0.01f) > 0.25f)
        assertEquals(1f, AmplitudeSmoother.shape(0.9f), 0f)
        assertEquals(0f, AmplitudeSmoother.shape(-1f), 0f)
        assertTrue(AmplitudeSmoother.shape(0.05f) > AmplitudeSmoother.shape(0.01f))
    }

    @Test fun steadySoundSettlesOnItsShapedLevel() {
        val s = AmplitudeSmoother()
        feedFor(s, 0.04f, 1500f)
        assertEquals(AmplitudeSmoother.shape(0.04f), s.level, 0.02f)
        assertFalse(s.quiet)
    }

    @Test fun risesFasterThanItFalls() {
        val up = AmplitudeSmoother(); up.feed(0.1f)
        up.advance(60f)
        val rise = up.level
        val down = AmplitudeSmoother(); feedFor(down, 0.1f, 1500f)
        val high = down.level
        down.feed(0f); down.advance(60f)
        val fall = high - down.level
        assertTrue("rise $rise should beat fall $fall", rise > fall)
    }

    @Test fun aSingleSpikeDoesNotJump() {
        val s = AmplitudeSmoother()
        feedFor(s, 0f, 300f)
        s.feed(0.3f)
        s.advance(16.7f)
        assertTrue("one frame moves under half way, was ${s.level}", s.level < 0.5f)
    }

    @Test fun frameRateDoesNotChangeTheCurve() {
        val a = AmplitudeSmoother(); a.feed(0.05f)
        val b = AmplitudeSmoother(); b.feed(0.05f)
        repeat(6) { a.advance(16.7f) }
        repeat(3) { b.advance(33.4f) }
        assertEquals(a.level, b.level, 0.01f)
    }

    @Test fun stoppedFeedingDecaysToQuiet() {
        val s = AmplitudeSmoother()
        feedFor(s, 0.1f, 600f)
        assertFalse(s.quiet)
        repeat(90) { s.advance(16.7f) }
        assertTrue("level ${s.level}", s.quiet)
    }

    @Test fun levelStaysInUnitRange() {
        val s = AmplitudeSmoother()
        for (rms in listOf(0f, 5f, 0.001f, 0.3f, -2f, Float.NaN)) { s.feed(rms); repeat(10) { s.advance(16.7f) }; assertTrue(s.level in 0f..1f) }
    }

    @Test fun breathIsSlowAndBounded() {
        var lo = 1f; var hi = 0f
        var t = 0f
        while (t < 5200f) { val b = Breath.at(t); lo = minOf(lo, b); hi = maxOf(hi, b); t += 10f }
        assertTrue(lo >= 0f && hi <= 1f)
        assertTrue(lo < 0.05f && hi > 0.95f)
        assertEquals(Breath.at(0f), Breath.at(Breath.PERIOD_MS), 1e-4f)
        assertTrue("never jumps: ${Math.abs(Breath.at(10f) - Breath.at(0f))}", Math.abs(Breath.at(10f) - Breath.at(0f)) < 0.01f)
    }
}
