package ly.anoma.hex.speech

object CohereNative {
    init { System.loadLibrary("hexcohere") }

    external fun prewarm(file: String, threads: Int, generation: Long): Boolean

    external fun cancel(generation: Long)

    external fun release()

    external fun decode(
        file: String,
        pcm: ShortArray,
        offset: Int,
        count: Int,
        minSamples: Int,
        threads: Int,
        language: String,
        generation: Long,
    ): ByteArray?
}
