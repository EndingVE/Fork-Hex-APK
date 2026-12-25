package ly.anoma.hex.speech

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CaptureModelLifecycleTest {
    @Before fun resetClients() = CaptureClients.resetForTests()
    @After fun cleanClients() = CaptureClients.resetForTests()

    private class FakeRecognizer : Recognizer {
        var prewarmCalls = 0
        val prewarmed = mutableListOf<Long>()
        val prewarmedModels = mutableListOf<SpeechModel?>()
        var releaseCalls = 0
        val cancelled = mutableListOf<Long>()

        override fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?): String? = null
        override fun prewarm(generation: Long): Boolean {
            prewarmCalls++
            prewarmed += generation
            return true
        }
        override fun prewarmWithModel(generation: Long, speechModel: SpeechModel?): Boolean {
            prewarmCalls++
            prewarmed += generation
            prewarmedModels += speechModel
            return true
        }
        override fun cancel(generation: Long) {
            cancelled += generation
        }
        override fun release() {
            releaseCalls++
        }
    }

    private class LegacyRecognizer : Recognizer {
        override fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?): String? = "ok"
    }

    private class CopyingRecognizer : Recognizer {
        var decodedCount = -1
        var decoded = shortArrayOf()

        override fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?): String? {
            decodedCount = count
            decoded = pcm.copyOf(count)
            return "ok"
        }
    }

    @Test fun startSchedulesPrewarmAsModelWorkBeforeRecordingNeedsIt() {
        val recognizer = FakeRecognizer()
        val tasks = mutableListOf<() -> Unit>()
        val lifecycle = CaptureModelLifecycle(recognizer, { tasks += it }, { true })
        lifecycle.start()
        assertEquals(0, recognizer.prewarmCalls)
        assertEquals(1, tasks.size)
        tasks.removeAt(0)()
        assertEquals(1, recognizer.prewarmCalls)
    }

    @Test fun prewarmReceivesTheSameTicketGeneration() {
        val recognizer = FakeRecognizer()
        val tasks = mutableListOf<() -> Unit>()
        val lifecycle = CaptureModelLifecycle(recognizer, { tasks += it }, { true })
        val generation = lifecycle.start()
        tasks.removeAt(0)()
        assertEquals(listOf(generation), recognizer.prewarmed)
    }

    @Test fun generationsIncreaseMonotonicallyAcrossTickets() {
        val lifecycle = CaptureModelLifecycle(FakeRecognizer(), {}, { true })
        val first = lifecycle.start()
        val second = lifecycle.start()
        assertTrue("first $first, second $second", second > first)
    }

    @Test fun cancellationUsesTheTicketGenerationImmediately() {
        val recognizer = FakeRecognizer()
        val tasks = mutableListOf<() -> Unit>()
        val lifecycle = CaptureModelLifecycle(recognizer, { tasks += it }, { true })
        val generation = lifecycle.start()
        lifecycle.cancel(generation)
        assertEquals(listOf(generation), recognizer.cancelled)
    }

    @Test fun memoryTrimmingReleasesOnlyAfterTheCaptureIsIdle() {
        val recognizer = FakeRecognizer()
        var idle = false
        val lifecycle = CaptureModelLifecycle(recognizer, { it() }, { idle })
        lifecycle.trimMemory()
        assertEquals(0, recognizer.releaseCalls)
        idle = true
        lifecycle.trimMemory()
        assertEquals(1, recognizer.releaseCalls)
    }

    @Test fun idleUnloadWaitsUntilEveryRegisteredCaptureClientIsIdle() {
        val recognizer = FakeRecognizer()
        val lifecycle = CaptureModelLifecycle(recognizer, { it() }, { true })
        var otherIdle = false
        CaptureClients.register { true }
        CaptureClients.register { otherIdle }
        lifecycle.trimMemory(respectSharedClients = true)
        assertEquals(0, recognizer.releaseCalls)
        otherIdle = true
        lifecycle.trimMemory(respectSharedClients = true)
        assertEquals(1, recognizer.releaseCalls)
    }

    @Test fun processClientReferencesReportTheFinalClose() {
        val first = CaptureClients.register()
        val second = CaptureClients.register()
        assertTrue(CaptureClients.sharedWithAnotherClient())
        assertFalse(CaptureClients.unregister(first))
        assertFalse(CaptureClients.sharedWithAnotherClient())
        assertTrue(CaptureClients.unregister(second))
    }

    @Test fun closeReleasesTheCachedModelDirectly() {
        val recognizer = FakeRecognizer()
        val lifecycle = CaptureModelLifecycle(recognizer, {}, { true })
        lifecycle.release()
        assertEquals(1, recognizer.releaseCalls)
    }

    @Test fun theIdleUnloadDelayIsOneHundredEightySeconds() {
        assertEquals(180_000L, MicCapture.IDLE_UNLOAD_MS)
    }

    @Test fun legacyRecognizersKeepTheOptionalLifecycleMethodsAndDecodeOverload() {
        val recognizer = LegacyRecognizer()
        assertTrue(recognizer.prewarm())
        assertTrue(recognizer.prewarm(1))
        assertTrue(recognizer.prewarmWithModel(1, SpeechModel.Orukeet))
        recognizer.cancel(1)
        recognizer.release()
        assertEquals(180_000L, recognizer.idleUnloadMs())
        assertEquals(45_000L, MicCapture.ORUKEET_IDLE_UNLOAD_MS)
        assertEquals("ok", recognizer.decode(ShortArray(1), 1, "en", false, null, 99L))
        assertEquals(
            DecodeResult("ok", SpeechModel.WhisperTiny),
            recognizer.decodeDetailed(ShortArray(1), 0, 1, 1, "en", false, null, 99L, SpeechModel.Orukeet),
        )
    }

    @Test fun startWithFrozenModelPassesSnapshotToPrewarm() {
        val recognizer = FakeRecognizer()
        val tasks = mutableListOf<() -> Unit>()
        val lifecycle = CaptureModelLifecycle(recognizer, { tasks += it }, { true })
        val generation = lifecycle.start(SpeechModel.CohereNano)
        tasks.removeAt(0)()
        assertEquals(listOf(generation), recognizer.prewarmed)
        assertEquals(listOf<SpeechModel?>(SpeechModel.CohereNano), recognizer.prewarmedModels)
    }

    @Test fun theOffsetDecodeFallbackCopiesOnlyOnceAndPadsToTheMinimumLength() {
        val recognizer = CopyingRecognizer()
        val pcm = shortArrayOf(1, 2, 3, 4, 5, 6)
        assertEquals("ok", recognizer.decode(pcm, 2, 3, 5, "en", false, null, 99L))
        assertEquals(5, recognizer.decodedCount)
        assertTrue(recognizer.decoded.contentEquals(shortArrayOf(3, 4, 5, 0, 0)))
    }
}
