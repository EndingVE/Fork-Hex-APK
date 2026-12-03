package ly.anoma.hex.speech

import kotlin.math.sqrt

internal object AudioTrim {
    fun trim(pcm: ShortArray, count: Int, sampleRate: Int = 16_000): IntRange {
        require(sampleRate > 0)
        val available = count.coerceIn(0, pcm.size)
        if (available == 0) return IntRange.EMPTY
        val window = (sampleRate * 20 / 1000).coerceAtLeast(1)
        var firstVoice = -1
        var lastVoiceEnd = -1
        var offset = 0
        while (offset < available) {
            val end = minOf(offset + window, available)
            var energy = 0.0
            for (i in offset until end) {
                val sample = pcm[i] / 32768.0
                energy += sample * sample
            }
            if (sqrt(energy / (end - offset)) > 0.004) {
                if (firstVoice < 0) firstVoice = offset
                lastVoiceEnd = end
            }
            offset = end
        }
        if (firstVoice < 0) return IntRange.EMPTY

        val leadingPad = sampleRate * 150 / 1000
        val trailingPad = sampleRate * 200 / 1000
        val start = (firstVoice - leadingPad).coerceAtLeast(0)
        val end = minOf(lastVoiceEnd + trailingPad, available)
        return if (end > start) start until end else IntRange.EMPTY
    }
}
