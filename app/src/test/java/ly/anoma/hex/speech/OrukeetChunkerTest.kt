package ly.anoma.hex.speech

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrukeetChunkerTest {
    private val sr = OrukeetChunker.SAMPLE_RATE

    private fun tone(samples: Int, amp: Short = 14_000): ShortArray = ShortArray(samples) { i ->
        (sin(2.0 * PI * 220.0 * i / sr) * amp).toInt().toShort()
    }

    private fun assertOverlapCoverage(chunks: List<OrukeetChunker.Chunk>, offset: Int, count: Int) {
        assertTrue("Chunks must not be empty", chunks.isNotEmpty())
        val end = offset + count
        assertEquals("First chunk must start at offset", offset, chunks.first().offset)
        var coveredUntil = offset
        for (i in chunks.indices) {
            val chunk = chunks[i]
            assertTrue("Chunk count must be positive", chunk.count > 0)
            assertTrue("Chunk must stay within threshold", chunk.count <= OrukeetChunker.CHUNK_THRESHOLD_SAMPLES)
            assertTrue("Chunk start must stay within slice bounds", chunk.offset >= offset)
            assertTrue("Chunk end must stay within slice bounds", chunk.offset + chunk.count <= end)
            if (i > 0) {
                val prev = chunks[i - 1]
                val prevEnd = prev.offset + prev.count
                val overlap = prevEnd - chunk.offset
                assertTrue("Expected positive overlap <= ${OrukeetChunker.OVERLAP_SAMPLES}, got $overlap",
                    overlap in 0..OrukeetChunker.OVERLAP_SAMPLES)
                assertTrue("Chunk must advance past previous end", chunk.offset + chunk.count > prevEnd)
            }
            assertTrue("Chunks must have no gap", chunk.offset <= coveredUntil)
            coveredUntil = maxOf(coveredUntil, chunk.offset + chunk.count)
        }
        assertEquals("Chunks must cover full slice", end, coveredUntil)
    }

    @Test
    fun shortAndBoundaryClipsReturnSingleChunk() {
        val exact = ShortArray(OrukeetChunker.CHUNK_THRESHOLD_SAMPLES)
        assertEquals(
            listOf(OrukeetChunker.Chunk(0, OrukeetChunker.CHUNK_THRESHOLD_SAMPLES)),
            OrukeetChunker.split(exact, 0, exact.size),
        )
        val short = ShortArray(4 * sr)
        assertEquals(listOf(OrukeetChunker.Chunk(sr, 2 * sr)), OrukeetChunker.split(short, sr, 2 * sr))
        assertTrue(OrukeetChunker.split(short, 0, 0).isEmpty())
        assertTrue(OrukeetChunker.split(short, -1, 100).isEmpty())
        assertTrue(OrukeetChunker.split(short, short.size - 10, 20).isEmpty())
    }

    @Test
    fun splitsThirtyAndSixtySecondClipsInsideSilenceValleys() {
        // 30s clip with silence valley centered at 12.8s (within 12s ± 2s search window)
        val pcm30 = tone(30 * sr)
        val valleyStart = (12.5 * sr).toInt()
        val valleyEnd = (13.1 * sr).toInt()
        for (i in valleyStart until valleyEnd) pcm30[i] = 0

        val chunks30 = OrukeetChunker.split(pcm30, 0, pcm30.size)
        assertOverlapCoverage(chunks30, 0, pcm30.size)
        val firstEnd30 = chunks30[0].offset + chunks30[0].count
        assertTrue("Expected split inside silence valley, got $firstEnd30", firstEnd30 in valleyStart until valleyEnd)
        assertTrue(chunks30.all { it.count <= OrukeetChunker.CHUNK_THRESHOLD_SAMPLES })
        assertEquals(OrukeetChunker.OVERLAP_SAMPLES, firstEnd30 - chunks30[1].offset)

        // 60s clip with multiple valleys near 11s, 23s, 35s, 47s
        val pcm60 = tone(60 * sr)
        val valleys = listOf(11.0, 23.0, 35.0, 47.0).map { sec ->
            val s = ((sec - 0.3) * sr).toInt()
            val e = ((sec + 0.3) * sr).toInt()
            for (i in s until e) pcm60[i] = 0
            s to e
        }
        val chunks60 = OrukeetChunker.split(pcm60, 0, pcm60.size)
        assertOverlapCoverage(chunks60, 0, pcm60.size)
        assertTrue("Expected 5 chunks for 60s clip with 12s target", chunks60.size == 5)
        for (i in 0 until valleys.size) {
            val boundary = chunks60[i].offset + chunks60[i].count
            val (s, e) = valleys[i]
            assertTrue("Boundary $i at $boundary should lie in silence valley [$s, $e)", boundary in s until e)
            assertEquals(OrukeetChunker.OVERLAP_SAMPLES, boundary - chunks60[i + 1].offset)
        }
    }

    @Test
    fun continuousLoudClipStillSplitsWithinThreshold() {
        val pcm = tone(35 * sr)
        val chunks = OrukeetChunker.split(pcm, 0, pcm.size)
        assertOverlapCoverage(chunks, 0, pcm.size)
        assertTrue("Expected multiple chunks for 35s loud clip", chunks.size >= 3)
        assertTrue(chunks.all { it.count <= OrukeetChunker.CHUNK_THRESHOLD_SAMPLES })
    }

    @Test
    fun overlapRespectsThresholdOnNearLimitTailChunk() {
        val pcm = tone((27.0 * sr).toInt())
        val chunks = OrukeetChunker.split(pcm, 0, pcm.size)
        assertOverlapCoverage(chunks, 0, pcm.size)
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.count <= OrukeetChunker.CHUNK_THRESHOLD_SAMPLES })
    }

    @Test
    fun decodeChunksCancelsBetweenChunksAndNeverDecodesRemaining() {
        val chunks = listOf(
            OrukeetChunker.Chunk(0, 100),
            OrukeetChunker.Chunk(100, 100),
            OrukeetChunker.Chunk(200, 100),
        )
        var cancelled = false
        val visited = mutableListOf<Int>()
        val result = OrukeetChunker.decodeChunks(chunks, { cancelled }) { chunk ->
            visited.add(chunk.offset)
            cancelled = true
            "part-${chunk.offset}"
        }
        assertNull(result)
        assertEquals(listOf(0), visited)

        val ok = OrukeetChunker.decodeChunks(chunks, { false }) { chunk -> "w${chunk.offset}" }
        assertEquals("w0 w100 w200", ok)
    }

    @Test
    fun joinTranscriptsTrimsAndDropsBlanks() {
        assertEquals("Hola mundo hoy", OrukeetChunker.joinTranscripts(listOf("  Hola ", "", "   ", "mundo\t", " hoy  ")))
        assertEquals("", OrukeetChunker.joinTranscripts(listOf("", "   ")))
    }

    @Test
    fun mergeChunkTranscriptsDeduplicatesOneToFourBoundaryWords() {
        // 1-word overlap with case and punctuation difference
        assertEquals("Hola mundo, hoy llueve", OrukeetChunker.mergeChunkTranscripts("Hola mundo,", "MUNDO hoy llueve"))
        // 2-word overlap
        assertEquals("vamos a la casa ahora", OrukeetChunker.mergeChunkTranscripts("vamos a la", "La casa ahora"))
        // 3-word overlap
        assertEquals("uno dos tres cuatro cinco", OrukeetChunker.mergeChunkTranscripts("uno dos tres cuatro", "dos, tres cuatro! cinco"))
        // 4-word overlap (maximum)
        assertEquals("a b c d e f", OrukeetChunker.mergeChunkTranscripts("a b c d e", "b c d e f"))
        // Next completely contained in overlap
        assertEquals("hola mundo bueno", OrukeetChunker.mergeChunkTranscripts("hola mundo bueno", "mundo bueno"))
        // Real repeated words outside the boundary overlap are preserved
        assertEquals("uno dos tres cuatro dos tres cinco", OrukeetChunker.mergeChunkTranscripts("uno dos tres cuatro", "dos tres cinco"))
        // Pure punctuation tokens do not falsely match
        assertEquals("hola — — mundo", OrukeetChunker.mergeChunkTranscripts("hola —", "— mundo"))
        // 5-word prefix that doesn't align within the 4-word boundary window is preserved
        assertEquals("a b c d e a b c d e f", OrukeetChunker.mergeChunkTranscripts("a b c d e", "a b c d e f"))
        assertEquals(
            "uno dos tres cuatro cinco seis",
            OrukeetChunker.joinTranscripts(listOf("uno dos tres cuatro", "tres cuatro cinco", "cuatro cinco seis")),
        )
    }

    @Test
    fun pendingReleaseDefersAndExecutesWhenLockIsContended() {
        val releaseCalls = AtomicInteger(0)
        val lockAcquired = CountDownLatch(1)
        val releaseRequested = CountDownLatch(1)
        OrukeetEngine.onReleaseHookForTest = { releaseCalls.incrementAndGet() }
        try {
            val worker = Thread {
                OrukeetEngine.withLockForTest {
                    lockAcquired.countDown()
                    assertTrue(releaseRequested.await(2, TimeUnit.SECONDS))
                }
            }
            worker.start()
            assertTrue(lockAcquired.await(2, TimeUnit.SECONDS))

            OrukeetEngine.release()
            assertTrue("Expected pendingRelease while lock is held", OrukeetEngine.isPendingReleaseForTest())
            assertEquals("Release must wait until holder unlocks", 0, releaseCalls.get())

            releaseRequested.countDown()
            worker.join(2_000)
            assertFalse("Worker should have exited", worker.isAlive)
            assertFalse("pendingRelease should be cleared after drain", OrukeetEngine.isPendingReleaseForTest())
            assertEquals("Expected deferred release to run once in finally", 1, releaseCalls.get())

            // Uncontended release runs immediately
            OrukeetEngine.release()
            assertFalse(OrukeetEngine.isPendingReleaseForTest())
            assertEquals(2, releaseCalls.get())
        } finally {
            OrukeetEngine.onReleaseHookForTest = null
        }
    }
}
