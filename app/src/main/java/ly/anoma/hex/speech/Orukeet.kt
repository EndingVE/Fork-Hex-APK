package ly.anoma.hex.speech

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal object OrukeetEngine {
    private val lock = Any()
    private var recognizer: OfflineRecognizer? = null
    private var loadedKey: String? = null
    private val cancelledGen = AtomicLong(0)

    fun cancel(generation: Long) {
        var current = cancelledGen.get()
        while (current < generation && !cancelledGen.compareAndSet(current, generation)) {
            current = cancelledGen.get()
        }
    }

    internal fun isCancelled(generation: Long): Boolean = cancelledGen.get() >= generation

    fun release() {
        synchronized(lock) {
            releaseLocked()
        }
    }

    fun prewarm(dir: File, threads: Int): Boolean {
        synchronized(lock) {
            return try {
                ensureLoadedLocked(dir, threads) != null
            } catch (_: Throwable) {
                releaseLocked()
                false
            }
        }
    }

    fun decode(dir: File, pcm: ShortArray, count: Int, threads: Int, generation: Long): String? {
        if (count < 1 || count > pcm.size || isCancelled(generation)) return null
        val floats = FloatArray(count) { i -> pcm[i] / 32768.0f }
        if (isCancelled(generation)) return null

        synchronized(lock) {
            if (isCancelled(generation)) return null
            val rec = try {
                ensureLoadedLocked(dir, threads)
            } catch (_: Throwable) {
                releaseLocked()
                return null
            } ?: return null
            if (isCancelled(generation)) return null

            var text = ""
            try {
                rec.createStream().use { stream ->
                    stream.acceptWaveform(floats, 16_000)
                    rec.decode(stream)
                    text = rec.getResult(stream).text
                }
            } catch (_: OutOfMemoryError) {
                releaseLocked()
                return null
            } catch (_: Throwable) {
                return null
            }
            if (isCancelled(generation)) return null
            return text.trim()
        }
    }

    private fun ensureLoadedLocked(dir: File, threads: Int): OfflineRecognizer? {
        val encoder = File(dir, "encoder.int8.onnx")
        val decoder = File(dir, "decoder.int8.onnx")
        val joiner = File(dir, "joiner.int8.onnx")
        val tokens = File(dir, "tokens.txt")
        val files = listOf(encoder, decoder, joiner, tokens)
        if (!files.all { it.isFile }) return null

        val clampedThreads = threads.coerceIn(1, 4)
        val key = "${dir.absolutePath}:$clampedThreads:${files.joinToString(":") { "${it.length()}:${it.lastModified()}" }}"
        if (recognizer != null && loadedKey == key) return recognizer

        releaseLocked()
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 128),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    joiner = joiner.absolutePath,
                ),
                tokens = tokens.absolutePath,
                modelType = "nemo_transducer",
                numThreads = clampedThreads,
                provider = "cpu",
                debug = false,
            ),
            decodingMethod = "greedy_search",
        )
        val created = OfflineRecognizer(assetManager = null, config = config)
        recognizer = created
        loadedKey = key
        return created
    }

    private fun releaseLocked() {
        runCatching { recognizer?.release() }
        recognizer = null
        loadedKey = null
    }
}
