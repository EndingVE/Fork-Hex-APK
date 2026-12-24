package ly.anoma.hex.speech

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrukeetChunkerTest {
    private val sr = OrukeetChunker.SAMPLE_RATE

    private fun tone(samples: Int, amp: Short = 14_000): ShortArray = ShortArray(samples) { i ->
        (sin(2.0 * PI * 220.0 * i / sr) * amp).toInt().toShort()
    }

    private fun assertContiguousCoverage(chunks: List<OrukeetChunker.Chunk>, offset: Int, count: Int) {
        assertTrue("Chunks must not be empty", chunks.isNotEmpty())
        var cursor = offset
        for (chunk in chunks) {
            assertTrue("Chunk count must be positive", chunk.count > 0)
            assertEquals("Chunks must be contiguous with no gaps or overlaps", cursor, chunk.offset)
            cursor += chunk.count
        }
        assertEquals("Chunks must cover full slice", offset + count, cursor)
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
        assertContiguousCoverage(chunks30, 0, pcm30.size)
        assertTrue("Expected split inside silence valley, got ${chunks30[0].count}", chunks30[0].count in valleyStart until valleyEnd)
        assertTrue(chunks30.all { it.count <= OrukeetChunker.CHUNK_THRESHOLD_SAMPLES })

        // 60s clip with multiple valleys near 11s, 23s, 35s, 47s
        val pcm60 = tone(60 * sr)
        val valleys = listOf(11.0, 23.0, 35.0, 47.0).map { sec ->
            val s = ((sec - 0.3) * sr).toInt()
            val e = ((sec + 0.3) * sr).toInt()
            for (i in s until e) pcm60[i] = 0
            s to e
        }
        val chunks60 = OrukeetChunker.split(pcm60, 0, pcm60.size)
        assertContiguousCoverage(chunks60, 0, pcm60.size)
        assertTrue("Expected 5 chunks for 60s clip with 12s target", chunks60.size == 5)
        var boundary = 0
        for (i in 0 until valleys.size) {
            boundary += chunks60[i].count
            val (s, e) = valleys[i]
            assertTrue("Boundary $i at $boundary should lie in silence valley [$s, $e)", boundary in s until e)
        }
    }

    @Test
    fun continuousLoudClipStillSplitsWithinThreshold() {
        val pcm = tone(35 * sr)
        val chunks = OrukeetChunker.split(pcm, 0, pcm.size)
        assertContiguousCoverage(chunks, 0, pcm.size)
        assertTrue("Expected multiple chunks for 35s loud clip", chunks.size >= 3)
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
}
