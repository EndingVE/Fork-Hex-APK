package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicCaptureVadTest {
    private val rate = 16_000
    private val windowSamples = rate * 20 / 1000 // 320 samples (20 ms)

    private fun feedFrames(tracker: VoiceActivityTracker, frameCount: Int, amplitude: Short) {
        val frame = ShortArray(windowSamples) { amplitude }
        repeat(frameCount) {
            tracker.accept(frame, 0, frame.size)
        }
    }

    @Test
    fun calibratesNoiseFloorFromFirstTenFramesAndIgnoresSteadyCafeNoise() {
        val tracker = VoiceActivityTracker(rate)
        // 10 frames (200 ms) of steady ambient cafe hum below MAX_NOISE_FLOOR_POWER (amp 200 -> power 40,000)
        feedFrames(tracker, VoiceActivityTracker.CALIBRATION_WINDOW_COUNT, 200)
        assertTrue(tracker.isCalibrated)
        assertEquals(40_000.0, tracker.noiseFloorPower, 1.0)
        assertEquals(160_000.0, tracker.voiceThresholdPower, 1.0)
        assertFalse("Cafe hum must not trigger voice active", tracker.heardVoice)
        assertEquals(0, tracker.voicedSamples)

        // Continue steady cafe hum for 1 second -> still silent
        feedFrames(tracker, 50, 200)
        assertFalse(tracker.heardVoice)
        assertEquals(0L, tracker.silenceAfterVoiceMs)

        // Speech at amp 1000 (power 1,000,000) exceeds calibrated threshold
        feedFrames(tracker, 15, 1_000)
        assertTrue(tracker.heardVoice)
        assertEquals(0L, tracker.silenceAfterVoiceMs)
        assertEquals(15 * windowSamples, tracker.voicedSamples)

        // Returning to cafe hum advances silence duration cleanly
        feedFrames(tracker, 50, 200) // 1000 ms
        assertEquals(1_000L, tracker.silenceAfterVoiceMs)

        // Louder startup (amp 500 -> power 250,000) caps cleanly at MAX_NOISE_FLOOR_POWER (90,000)
        val capped = VoiceActivityTracker(rate)
        feedFrames(capped, VoiceActivityTracker.CALIBRATION_WINDOW_COUNT, 500)
        assertTrue(capped.isCalibrated)
        assertEquals(VoiceActivityTracker.MAX_NOISE_FLOOR_POWER, capped.noiseFloorPower, 1.0)
        assertEquals(VoiceActivityTracker.MAX_NOISE_FLOOR_POWER * 4.0, capped.voiceThresholdPower, 1.0)
    }

    @Test
    fun quietMicUsesSafeMinimumFloorAndDetectsSoftSpeech() {
        val tracker = VoiceActivityTracker(rate)
        feedFrames(tracker, VoiceActivityTracker.CALIBRATION_WINDOW_COUNT, 0)
        assertTrue(tracker.isCalibrated)
        assertEquals(0.0, tracker.noiseFloorPower, 0.0)
        assertEquals(AudioTrim.VOICE_THRESHOLD_POWER, tracker.voiceThresholdPower, 0.001)

        // Amplitude 131 stays below the minimum floor
        feedFrames(tracker, 5, 131)
        assertFalse(tracker.heardVoice)

        // Amplitude 148 triggers voice on a quiet mic
        feedFrames(tracker, 5, 148)
        assertTrue(tracker.heardVoice)
    }

    @Test
    fun immediateSpeechStillDetectedWithCappedNoiseFloor() {
        // Speech starting at frame 0 (amp 2000) caps the ambient floor below speech level
        val immediate = VoiceActivityTracker(rate)
        feedFrames(immediate, 15, 2_000)
        assertTrue(immediate.isCalibrated)
        assertEquals(VoiceActivityTracker.MAX_NOISE_FLOOR_POWER, immediate.noiseFloorPower, 0.01)
        assertTrue(immediate.heardVoice)
        assertEquals(0, immediate.firstVoice)

        // Speech starting halfway through calibration (frame 5) keeps floor near 0
        val midCalibration = VoiceActivityTracker(rate)
        feedFrames(midCalibration, 5, 0)
        feedFrames(midCalibration, 5, 2_000)
        assertTrue(midCalibration.isCalibrated)
        assertEquals(0.0, midCalibration.noiseFloorPower, 0.01)
        assertTrue(midCalibration.heardVoice)
        assertEquals(5 * windowSamples, midCalibration.firstVoice)
    }

    @Test
    fun shouldAutoStopRequiresPositiveThresholdHeardVoiceAndSustainedSilence() {
        assertFalse(VoiceActivityTracker.shouldAutoStop(elapsedMs = 5_000L, silenceAfterVoiceMs = 3_000L, autoStopMs = 0L, heardVoice = true))
        assertFalse(VoiceActivityTracker.shouldAutoStop(elapsedMs = 5_000L, silenceAfterVoiceMs = 3_000L, autoStopMs = -100L, heardVoice = true))
        assertFalse(VoiceActivityTracker.shouldAutoStop(elapsedMs = 5_000L, silenceAfterVoiceMs = 3_000L, autoStopMs = 1_500L, heardVoice = false))
        assertFalse(VoiceActivityTracker.shouldAutoStop(elapsedMs = 5_000L, silenceAfterVoiceMs = 1_499L, autoStopMs = 1_500L, heardVoice = true))
        assertFalse(VoiceActivityTracker.shouldAutoStop(elapsedMs = 1_000L, silenceAfterVoiceMs = 1_500L, autoStopMs = 1_500L, heardVoice = true))
        assertTrue(VoiceActivityTracker.shouldAutoStop(elapsedMs = 1_500L, silenceAfterVoiceMs = 1_500L, autoStopMs = 1_500L, heardVoice = true))
        assertTrue(VoiceActivityTracker.shouldAutoStop(elapsedMs = 8_000L, silenceAfterVoiceMs = 2_000L, autoStopMs = 1_500L, heardVoice = true))
    }

    @Test
    fun isNearLimitTriggersAtFiftyFiveSeconds() {
        assertFalse(VoiceActivityTracker.isNearLimit(0L))
        assertFalse(VoiceActivityTracker.isNearLimit(54_999L))
        assertTrue(VoiceActivityTracker.isNearLimit(55_000L))
        assertTrue(VoiceActivityTracker.isNearLimit(60_000L))
    }
}
