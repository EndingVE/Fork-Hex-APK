package ly.anoma.hex.speech

internal object AudioTrim {
    internal const val VOICE_THRESHOLD_POWER = 17_179.869184

    fun trim(pcm: ShortArray, count: Int, sampleRate: Int = 16_000): IntRange {
        require(sampleRate > 0)
        val available = count.coerceIn(0, pcm.size)
        if (available == 0) return IntRange.EMPTY
        val window = (sampleRate * 20 / 1000).coerceAtLeast(1)
        val tracker = VoiceActivityTracker(sampleRate)
        var offset = 0
        while (offset < available) {
            val end = minOf(offset + window, available)
            tracker.accept(pcm, offset, end - offset)
            offset = end
        }
        return tracker.finish(available)
    }

    internal fun isVoicedWindow(
        sumSquares: Long,
        count: Int,
        thresholdPower: Double = VOICE_THRESHOLD_POWER,
    ): Boolean = count > 0 && sumSquares.toDouble() > count.toDouble() * thresholdPower
}

internal class VoiceActivityTracker(private val sampleRate: Int) {
    private data class PendingWindow(val start: Int, val end: Int, val count: Int, val energy: Long)

    private val window = (sampleRate * 20 / 1000).coerceAtLeast(1)
    private val leadingPad = sampleRate * 150 / 1000
    private val trailingPad = sampleRate * 200 / 1000
    private val calibrationWindows = ArrayList<PendingWindow>(CALIBRATION_WINDOW_COUNT)
    private var calibrated = false
    private var windowStart = 0
    private var windowCount = 0
    private var windowEnergy = 0L
    private var silenceSamples = 0
    var noiseFloorPower = 0.0
        private set
    var voiceThresholdPower = AudioTrim.VOICE_THRESHOLD_POWER
        private set
    var firstVoice = -1
        private set
    var lastVoiceEnd = -1
        private set
    var voicedSamples = 0
        private set
    val heardVoice: Boolean
        get() = firstVoice >= 0
    val silenceAfterVoiceMs: Long
        get() = if (heardVoice) silenceSamples * 1000L / sampleRate else 0L
    val isCalibrated: Boolean
        get() = calibrated

    fun accept(pcm: ShortArray, offset: Int, count: Int): Long {
        require(offset >= 0 && count >= 0 && count <= pcm.size - offset)
        var totalEnergy = 0L
        for (i in offset until offset + count) {
            val sample = pcm[i].toLong()
            val square = sample * sample
            totalEnergy += square
            windowEnergy += square
            windowCount++
            if (windowCount == window) closeWindow(windowStart + windowCount)
        }
        return totalEnergy
    }

    fun finish(available: Int): IntRange {
        if (windowCount > 0) closeWindow(windowStart + windowCount)
        if (!calibrated) finalizeCalibration()
        if (firstVoice < 0) return IntRange.EMPTY
        val start = (firstVoice - leadingPad).coerceAtLeast(0)
        val end = minOf(lastVoiceEnd + trailingPad, available)
        return if (end > start) start until end else IntRange.EMPTY
    }

    private fun closeWindow(end: Int) {
        if (!calibrated) {
            calibrationWindows.add(PendingWindow(windowStart, end, windowCount, windowEnergy))
            if (calibrationWindows.size >= CALIBRATION_WINDOW_COUNT) finalizeCalibration()
        } else {
            classifyWindow(windowStart, end, windowCount, windowEnergy, allowDownwardAdjust = true)
        }
        windowStart = end
        windowCount = 0
        windowEnergy = 0L
    }

    private fun finalizeCalibration() {
        calibrated = true
        if (calibrationWindows.isEmpty()) return
        val powers = DoubleArray(calibrationWindows.size) { i ->
            val w = calibrationWindows[i]
            w.energy.toDouble() / w.count.toDouble()
        }
        powers.sort()
        // Lower quartile keeps calibration resilient when speech begins mid-window.
        val ambientPower = powers[powers.size / 4].coerceIn(0.0, MAX_NOISE_FLOOR_POWER)
        noiseFloorPower = ambientPower
        voiceThresholdPower = maxOf(AudioTrim.VOICE_THRESHOLD_POWER, ambientPower * NOISE_FLOOR_MULTIPLIER)
        for (w in calibrationWindows) {
            classifyWindow(w.start, w.end, w.count, w.energy, allowDownwardAdjust = false)
        }
        calibrationWindows.clear()
    }

    private fun classifyWindow(
        start: Int,
        end: Int,
        count: Int,
        energy: Long,
        allowDownwardAdjust: Boolean,
    ) {
        if (AudioTrim.isVoicedWindow(energy, count, voiceThresholdPower)) {
            if (firstVoice < 0) firstVoice = start
            lastVoiceEnd = end
            voicedSamples += count
            silenceSamples = 0
        } else {
            if (allowDownwardAdjust && count > 0) {
                val windowPower = energy.toDouble() / count.toDouble()
                if (windowPower < noiseFloorPower) {
                    noiseFloorPower = noiseFloorPower * (1.0 - NOISE_FLOOR_DOWNWARD_ALPHA) +
                        windowPower * NOISE_FLOOR_DOWNWARD_ALPHA
                    voiceThresholdPower = maxOf(
                        AudioTrim.VOICE_THRESHOLD_POWER,
                        noiseFloorPower * NOISE_FLOOR_MULTIPLIER,
                    )
                }
            }
            if (firstVoice >= 0) {
                silenceSamples += count
            }
        }
    }

    companion object {
        internal const val CALIBRATION_WINDOW_COUNT = 10
        internal const val NOISE_FLOOR_MULTIPLIER = 4.0
        internal const val MAX_NOISE_FLOOR_POWER = 90_000.0
        internal const val NOISE_FLOOR_DOWNWARD_ALPHA = 0.2
        internal const val NEAR_LIMIT_MS = 55_000L

        fun shouldAutoStop(
            elapsedMs: Long,
            silenceAfterVoiceMs: Long,
            autoStopMs: Long,
            heardVoice: Boolean,
        ): Boolean = autoStopMs > 0L && heardVoice && elapsedMs >= autoStopMs && silenceAfterVoiceMs >= autoStopMs

        fun isNearLimit(elapsedMs: Long): Boolean = elapsedMs >= NEAR_LIMIT_MS
    }
}
