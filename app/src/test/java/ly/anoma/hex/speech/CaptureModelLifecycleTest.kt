package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureModelLifecycleTest {
    private class FakeRecognizer : Recognizer {
        var prewarmCalls = 0
        var releaseCalls = 0
        val cancelled = mutableListOf<Long>()

        override fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?): String? = null
        override fun prewarm(): Boolean {
            prewarmCalls++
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
        recognizer.cancel(1)
        recognizer.release()
        assertEquals(180_000L, recognizer.idleUnloadMs())
        assertEquals(45_000L, MicCapture.ORUKEET_IDLE_UNLOAD_MS)
        assertEquals("ok", recognizer.decode(ShortArray(1), 1, "en", false, null, 99L))
    }
}
