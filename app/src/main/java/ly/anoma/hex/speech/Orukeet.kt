package ly.anoma.hex.speech

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

internal object OrukeetChunker {
    const val SAMPLE_RATE = 16_000
    const val CHUNK_THRESHOLD_SAMPLES = 15 * SAMPLE_RATE
    const val TARGET_CHUNK_SAMPLES = 12 * SAMPLE_RATE
    const val SEARCH_RADIUS_SAMPLES = 2 * SAMPLE_RATE
    const val MIN_HEAD_SAMPLES = 4 * SAMPLE_RATE
    const val MIN_TAIL_SAMPLES = 3 * SAMPLE_RATE
    const val OVERLAP_SAMPLES = 6_400
    const val MAX_OVERLAP_WORDS = 4
    const val RMS_WINDOW_SAMPLES = 1_600
    const val RMS_STEP_SAMPLES = 400
    private val WHITESPACE_REGEX = Regex("\\s+")

    internal data class Chunk(val offset: Int, val count: Int)

    fun split(pcm: ShortArray, offset: Int, count: Int): List<Chunk> {
        if (count <= 0 || offset < 0 || count > pcm.size - offset) return emptyList()
        if (count <= CHUNK_THRESHOLD_SAMPLES) return listOf(Chunk(offset, count))

        val end = offset + count
        val chunks = ArrayList<Chunk>((count + TARGET_CHUNK_SAMPLES - 1) / TARGET_CHUNK_SAMPLES)
        var pos = offset
        while (pos < end) {
            val remaining = end - pos
            if (remaining <= CHUNK_THRESHOLD_SAMPLES) {
                val tailStart = if (chunks.isEmpty()) {
                    pos
                } else {
                    val maxOverlap = (CHUNK_THRESHOLD_SAMPLES - remaining).coerceAtLeast(0)
                    pos - minOf(OVERLAP_SAMPLES, maxOverlap, pos - offset)
                }
                chunks.add(Chunk(tailStart, end - tailStart))
                break
            }
            val chunkStart = if (chunks.isEmpty()) offset else maxOf(offset, pos - OVERLAP_SAMPLES)
            val maxEnd = minOf(end, chunkStart + CHUNK_THRESHOLD_SAMPLES)
            val target = pos + TARGET_CHUNK_SAMPLES
            val searchStart = maxOf(pos + MIN_HEAD_SAMPLES, target - SEARCH_RADIUS_SAMPLES)
            val searchEnd = minOf(end - MIN_TAIL_SAMPLES, target + SEARCH_RADIUS_SAMPLES, maxEnd)
            val splitAt = findLowestEnergySplit(pcm, pos, maxEnd, searchStart, searchEnd, target)
            chunks.add(Chunk(chunkStart, splitAt - chunkStart))
            pos = splitAt
        }
        return chunks
    }

    private fun findLowestEnergySplit(
        pcm: ShortArray,
        minBound: Int,
        maxBound: Int,
        searchStart: Int,
        searchEnd: Int,
        fallback: Int,
    ): Int {
        val half = RMS_WINDOW_SAMPLES / 2
        val firstCenter = maxOf(searchStart, minBound + half)
        val lastCenter = minOf(searchEnd, maxBound - half)
        if (firstCenter > lastCenter) {
            return fallback.coerceIn(minBound + 1, maxBound - 1)
        }
        var bestCenter = fallback.coerceIn(firstCenter, lastCenter)
        var bestEnergy = Double.POSITIVE_INFINITY
        var center = firstCenter
        while (center <= lastCenter) {
            val winStart = center - half
            var sumSq = 0.0
            for (i in winStart until winStart + RMS_WINDOW_SAMPLES) {
                val s = pcm[i].toDouble()
                sumSq += s * s
            }
            if (sumSq < bestEnergy || (sumSq == bestEnergy && kotlin.math.abs(center - fallback) < kotlin.math.abs(bestCenter - fallback))) {
                bestEnergy = sumSq
                bestCenter = center
            }
            center += RMS_STEP_SAMPLES
        }
        return bestCenter
    }

    fun mergeChunkTranscripts(prev: String, next: String): String {
        val left = prev.trim()
        val right = next.trim()
        if (left.isEmpty()) return right
        if (right.isEmpty()) return left

        val leftWords = left.split(WHITESPACE_REGEX)
        val rightWords = right.split(WHITESPACE_REGEX)
        val maxOverlap = minOf(MAX_OVERLAP_WORDS, leftWords.size, rightWords.size)
        for (overlap in maxOverlap downTo 1) {
            var matched = true
            for (i in 0 until overlap) {
                val a = normalizeOverlapWord(leftWords[leftWords.size - overlap + i])
                val b = normalizeOverlapWord(rightWords[i])
                if (a.isEmpty() || a != b) {
                    matched = false
                    break
                }
            }
            if (matched) {
                val suffix = rightWords.subList(overlap, rightWords.size)
                return if (suffix.isEmpty()) {
                    leftWords.joinToString(" ")
                } else {
                    (leftWords + suffix).joinToString(" ")
                }
            }
        }
        return (leftWords + rightWords).joinToString(" ")
    }

    private fun normalizeOverlapWord(word: String): String =
        word.trim { !it.isLetterOrDigit() }.lowercase(Locale.ROOT)

    fun joinTranscripts(parts: List<String>): String =
        parts.fold("") { acc, part -> mergeChunkTranscripts(acc, part) }

    internal fun decodeChunks(
        chunks: List<Chunk>,
        isCancelled: () -> Boolean,
        decodeOne: (Chunk) -> String?,
    ): String? {
        if (chunks.isEmpty()) return ""
        val parts = ArrayList<String>(chunks.size)
        for (chunk in chunks) {
            if (isCancelled()) return null
            val piece = decodeOne(chunk) ?: return null
            if (isCancelled()) return null
            parts.add(piece)
        }
        return joinTranscripts(parts)
    }
}

internal object OrukeetEngine {
    private data class LoadResult(val recognizer: OfflineRecognizer?, val created: Boolean)

    private val lock = ReentrantLock()
    private var recognizer: OfflineRecognizer? = null
    private var loadedKey: String? = null
    private val cancelledGen = AtomicLong(0)
    @Volatile private var pendingRelease = false
    @Volatile internal var onReleaseHookForTest: (() -> Unit)? = null

    fun cancel(generation: Long) {
        var current = cancelledGen.get()
        while (current < generation && !cancelledGen.compareAndSet(current, generation)) {
            current = cancelledGen.get()
        }
    }

    internal fun isCancelled(generation: Long): Boolean = cancelledGen.get() >= generation

    internal fun isPendingReleaseForTest(): Boolean = pendingRelease

    internal fun withLockForTest(block: () -> Unit) {
        lock.lock()
        try {
            block()
        } finally {
            finishPendingReleaseLocked()
            lock.unlock()
        }
    }

    fun release() {
        if (!lock.tryLock()) {
            pendingRelease = true
            if (!lock.tryLock()) return
        }
        try {
            pendingRelease = false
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
            finishPendingReleaseLocked()
            lock.unlock()
        }
    }

    fun decode(dir: File, pcm: ShortArray, count: Int, threads: Int, generation: Long): String? =
        decode(dir, pcm, 0, count, count, threads, generation)

    fun decode(dir: File, pcm: ShortArray, offset: Int, count: Int, minSamples: Int, threads: Int, generation: Long): String? {
        if (count < 1 || offset < 0 || count > pcm.size - offset || isCancelled(generation)) return null
        val chunks = OrukeetChunker.split(pcm, offset, count)
        if (chunks.isEmpty()) return null
        return OrukeetChunker.decodeChunks(chunks, { isCancelled(generation) }) { chunk ->
            val chunkMin = if (chunks.size == 1) minSamples else chunk.count
            decodeSingleChunk(dir, pcm, chunk.offset, chunk.count, chunkMin, threads, generation)
        }
    }

    private fun decodeSingleChunk(
        dir: File,
        pcm: ShortArray,
        offset: Int,
        count: Int,
        minSamples: Int,
        threads: Int,
        generation: Long,
    ): String? {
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
                    stream.acceptWaveform(floats, OrukeetChunker.SAMPLE_RATE)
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
            finishPendingReleaseLocked()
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

    private fun finishPendingReleaseLocked() {
        if (pendingRelease) {
            pendingRelease = false
            releaseLocked()
        }
    }

    private fun releaseLocked() {
        onReleaseHookForTest?.invoke()
        runCatching { recognizer?.release() }
        recognizer = null
        loadedKey = null
    }
}
