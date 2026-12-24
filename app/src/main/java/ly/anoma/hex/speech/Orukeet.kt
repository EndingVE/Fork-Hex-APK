package ly.anoma.hex.speech

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

internal object OrukeetEngine {
    private data class LoadResult(val recognizer: OfflineRecognizer?, val created: Boolean)

    private val lock = ReentrantLock()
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
        if (!lock.tryLock()) return
        try {
            releaseLocked()
        } finally {
            lock.unlock()
        }
    }

    fun prewarm(dir: File, threads: Int): Boolean = prewarm(dir, threads, Long.MAX_VALUE)

    fun prewarm(dir: File, threads: Int, generation: Long): Boolean {
        if (isCancelled(generation) || !lock.tryLock()) return false
        try {
            if (isCancelled(generation)) return false
            val loaded = try {
                ensureLoadedLocked(dir, threads)
            } catch (_: Throwable) {
                releaseLocked()
                return false
            }
            if (isCancelled(generation)) {
                if (loaded.created) releaseLocked()
                return false
            }
            return loaded.recognizer != null
        } finally {
            lock.unlock()
        }
    }

    fun decode(dir: File, pcm: ShortArray, count: Int, threads: Int, generation: Long): String? =
        decode(dir, pcm, 0, count, count, threads, generation)

    fun decode(dir: File, pcm: ShortArray, offset: Int, count: Int, minSamples: Int, threads: Int, generation: Long): String? {
        if (count < 1 || offset < 0 || count > pcm.size - offset || isCancelled(generation)) return null
        val inputCount = maxOf(count, minSamples)
        val floats = FloatArray(inputCount)
        for (i in 0 until count) floats[i] = pcm[offset + i] * (1.0f / 32768.0f)
        if (isCancelled(generation)) return null

        lock.lock()
        try {
            if (isCancelled(generation)) return null
            val rec = try {
                ensureLoadedLocked(dir, threads).recognizer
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
        } finally {
            lock.unlock()
        }
    }

    private fun ensureLoadedLocked(dir: File, threads: Int): LoadResult {
        val encoder = File(dir, "encoder.int8.onnx")
        val decoder = File(dir, "decoder.int8.onnx")
        val joiner = File(dir, "joiner.int8.onnx")
        val tokens = File(dir, "tokens.txt")
        val files = listOf(encoder, decoder, joiner, tokens)
        if (!files.all { it.isFile }) return LoadResult(null, created = false)

        val clampedThreads = threads.coerceIn(1, 4)
        val key = "${dir.absolutePath}:$clampedThreads:${files.joinToString(":") { "${it.length()}:${it.lastModified()}" }}"
        if (recognizer != null && loadedKey == key) return LoadResult(recognizer, created = false)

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
        return LoadResult(created, created = true)
    }

    private fun releaseLocked() {
        runCatching { recognizer?.release() }
        recognizer = null
        loadedKey = null
    }
}
