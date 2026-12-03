package ly.anoma.hex.speech

internal object AudioSizing {
    fun contextFrames(sampleCount: Int): Int {
        val neededFrames = (sampleCount + 319) / 320 + 64
        var context = ((neededFrames + 63) / 64) * 64
        if (context < 256) context = 256
        return if (context >= 1500) 0 else context
    }
}
