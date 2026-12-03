package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioSizingTest {
    @Test fun tinyCapturesUseTheMinimumContext() {
        assertEquals(256, AudioSizing.contextFrames(1))
        assertEquals(256, AudioSizing.contextFrames(16_000))
    }

    @Test fun contextGrowsContinuouslyWithTheCapture() {
        assertEquals(320, AudioSizing.contextFrames(4 * 16_000))
        assertEquals(512, AudioSizing.contextFrames(8 * 16_000))
    }

    @Test fun contextIsAlwaysAMultipleOfSixtyFourBelowTheFullWindow() {
        for (seconds in 1..20) {
            val context = AudioSizing.contextFrames(seconds * 16_000)
            if (context != 0) assertTrue(context % 64 == 0)
        }
    }

    @Test fun longCapturesKeepTheFullThirtySecondWindow() {
        assertEquals(0, AudioSizing.contextFrames(29 * 16_000))
        assertEquals(0, AudioSizing.contextFrames(30 * 16_000))
    }
}
