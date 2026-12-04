package ly.anoma.hex.speech

internal object AudioTrim {
    private const val VOICE_THRESHOLD_POWER = 17_179.869184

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

    internal fun isVoicedWindow(sumSquares: Long, count: Int): Boolean =
        count > 0 && sumSquares.toDouble() > count.toDouble() * VOICE_THRESHOLD_POWER
}

internal class VoiceActivityTracker(sampleRate: Int) {
    private val window = (sampleRate * 20 / 1000).coerceAtLeast(1)
    private val leadingPad = sampleRate * 150 / 1000
    private val trailingPad = sampleRate * 200 / 1000
    private var windowStart = 0
    private var windowCount = 0
    private var windowEnergy = 0L
    var firstVoice = -1
        private set
    var lastVoiceEnd = -1
        private set
    var voicedSamples = 0
        private set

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
        if (firstVoice < 0) return IntRange.EMPTY
        val start = (firstVoice - leadingPad).coerceAtLeast(0)
        val end = minOf(lastVoiceEnd + trailingPad, available)
        return if (end > start) start until end else IntRange.EMPTY
    }

    private fun closeWindow(end: Int) {
        if (AudioTrim.isVoicedWindow(windowEnergy, windowCount)) {
            if (firstVoice < 0) firstVoice = windowStart
            lastVoiceEnd = end
            voicedSamples += windowCount
        }
        windowStart = end
        windowCount = 0
        windowEnergy = 0L
    }
}
