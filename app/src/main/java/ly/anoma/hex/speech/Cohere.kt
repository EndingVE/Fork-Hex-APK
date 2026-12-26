package ly.anoma.hex.speech

import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal object CohereEngine {
    private val cancelledGen = AtomicLong(0)

    fun cancel(generation: Long) {
        var current = cancelledGen.get()
        while (current < generation && !cancelledGen.compareAndSet(current, generation)) {
            current = cancelledGen.get()
        }
        runCatching { CohereNative.cancel(generation) }
    }

    internal fun isCancelled(generation: Long): Boolean = cancelledGen.get() >= generation

    fun release() {
        runCatching { CohereNative.release() }
    }

    fun prewarm(file: File, threads: Int): Boolean = prewarm(file, threads, Long.MAX_VALUE)

    fun prewarm(file: File, threads: Int, generation: Long): Boolean {
        if (!file.isFile || isCancelled(generation)) return false
        val clampedThreads = threads.coerceIn(1, 4)
        return try {
            CohereNative.prewarm(file.absolutePath, clampedThreads, generation) && !isCancelled(generation)
        } catch (_: Throwable) {
            false
        }
    }

    fun decode(
        file: File,
        pcm: ShortArray,
        count: Int,
        threads: Int,
        language: String,
        generation: Long,
    ): String? = decode(file, pcm, 0, count, count, threads, language, generation)

    fun decode(
        file: File,
        pcm: ShortArray,
        offset: Int,
        count: Int,
        minSamples: Int,
        threads: Int,
        language: String,
        generation: Long,
    ): String? {
        if (!file.isFile || count < 1 || offset < 0 || count > pcm.size - offset || isCancelled(generation)) {
            return null
        }
        val clampedThreads = threads.coerceIn(1, 4)
        val nativeLanguage = if (language.equals("auto", ignoreCase = true)) "" else language
        val bytes = try {
            CohereNative.decode(
                file = file.absolutePath,
                pcm = pcm,
                offset = offset,
                count = count,
                minSamples = minSamples,
                threads = clampedThreads,
                language = nativeLanguage,
                generation = generation,
            )
        } catch (_: OutOfMemoryError) {
            release()
            return null
        } catch (_: Throwable) {
            return null
        }
        if (isCancelled(generation)) return null
        return bytes?.decodeToString()?.trim()
    }
}
