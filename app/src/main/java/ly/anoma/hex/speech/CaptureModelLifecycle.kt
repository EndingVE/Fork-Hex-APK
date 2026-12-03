package ly.anoma.hex.speech

import java.util.concurrent.atomic.AtomicLong

internal class CaptureModelLifecycle(
    private val recognizer: Recognizer,
    private val modelRunner: (() -> Unit) -> Unit,
    private val isIdle: () -> Boolean,
) {
    fun start(): Long {
        val generation = nextGeneration()
        modelRunner {
            try {
                recognizer.prewarm()
            } catch (_: UnsatisfiedLinkError) {
            } catch (_: Exception) {
            }
        }
        return generation
    }

    fun cancel(generation: Long) = recognizer.cancel(generation)

    fun trimMemory() = modelRunner { if (isIdle()) recognizer.release() }

    fun release() = recognizer.release()

    companion object {
        private val generations = AtomicLong(0)
        fun nextGeneration(): Long = generations.incrementAndGet()
    }
}
