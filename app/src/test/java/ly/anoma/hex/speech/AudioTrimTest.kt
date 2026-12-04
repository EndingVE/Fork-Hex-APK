package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioTrimTest {
    private fun pcm(seconds: Int, rate: Int = 16_000) = ShortArray(seconds * rate)

    private fun speak(pcm: ShortArray, start: Int, end: Int, amplitude: Short = 2_000) {
        for (i in start until end) pcm[i] = amplitude
    }

    @Test fun keepsOneHundredFiftyMillisecondsBeforeAndTwoHundredAfterSpeech() {
        val rate = 16_000
        val pcm = pcm(4)
        speak(pcm, rate, rate * 2)
        assertEquals((rate - rate * 150 / 1000) until (rate * 2 + rate * 200 / 1000), AudioTrim.trim(pcm, pcm.size, rate))
    }

    @Test fun clipsTheLeadingPadAtTheStartOfTheCapture() {
        val rate = 16_000
        val pcm = pcm(3)
        speak(pcm, rate / 10, rate)
        val trimmed = AudioTrim.trim(pcm, pcm.size, rate)
        assertEquals(0, trimmed.first)
    }

    @Test fun returnsExactVoicedAndPadSubrangeWithinAvailableCount() {
        val rate = 16_000
        val pcm = pcm(4)
        val window = rate * 20 / 1000
        val voicedEnd = rate + window * 12
        speak(pcm, rate, voicedEnd)
        val trimmed = AudioTrim.trim(pcm, pcm.size, rate)
        assertEquals((rate - rate * 150 / 1000) until (voicedEnd + rate * 200 / 1000), trimmed)
    }

    @Test fun neverReadsOrExtendsPastAvailableCount() {
        val rate = 16_000
        val pcm = ShortArray(rate * 60)
        val count = rate * 2 + rate / 2
        speak(pcm, rate + rate / 2, count)
        speak(pcm, count, rate * 5, 2_000)
        val trimmed = AudioTrim.trim(pcm, count, rate)
        assertEquals((rate + rate / 2 - rate * 150 / 1000) until count, trimmed)
    }

    @Test fun allSilenceTrimsAway() {
        assertTrue(AudioTrim.trim(pcm(2), pcm(2).size).isEmpty())
    }

    @Test fun theVoiceThresholdMatchesMicCaptureAbovePointZeroZeroFour() {
        val rate = 16_000
        val quiet = pcm(1)
        speak(quiet, rate / 2, rate / 2 + rate / 50, 131)
        assertTrue(AudioTrim.trim(quiet, quiet.size, rate).isEmpty())
        val soft = pcm(1)
        speak(soft, rate / 2, rate / 2 + rate / 50, 148)
        assertTrue(!AudioTrim.trim(soft, soft.size, rate).isEmpty())
    }

    @Test fun streamingVoiceTrackingMatchesTheBatchTrimAcrossUnevenReads() {
        val rate = 16_000
        val pcm = pcm(3)
        speak(pcm, rate / 2, rate * 2)
        val tracker = VoiceActivityTracker(rate)
        var offset = 0
        while (offset < pcm.size) {
            val end = minOf(offset + 700, pcm.size)
            tracker.accept(pcm, offset, end - offset)
            offset = end
        }
        assertEquals(AudioTrim.trim(pcm, pcm.size, rate), tracker.finish(pcm.size))
    }

    @Test fun streamingEnergyUsesAnIntegerSumOfSquares() {
        val tracker = VoiceActivityTracker(16_000)
        assertEquals(25L, tracker.accept(shortArrayOf(3, -4), 0, 2))
        val window = 320
        assertTrue(!AudioTrim.isVoicedWindow(131L * 131L * window, window))
        assertTrue(AudioTrim.isVoicedWindow(148L * 148L * window, window))
    }
}
