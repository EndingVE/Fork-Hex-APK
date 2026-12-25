package ly.anoma.hex.speech

import java.util.concurrent.atomic.AtomicLong

internal object CaptureClients {
    internal class Client(val isIdle: () -> Boolean)

    private val lock = Any()
    private val clients = mutableSetOf<Client>()

    fun register(isIdle: () -> Boolean = { true }): Client {
        val client = Client(isIdle)
        synchronized(lock) { clients += client }
        return client
    }

    fun unregister(client: Client): Boolean = synchronized(lock) {
        clients.remove(client)
        clients.isEmpty()
    }

    fun sharedWithAnotherClient(): Boolean = synchronized(lock) { clients.size > 1 }

    fun noneRegistered(): Boolean = synchronized(lock) { clients.isEmpty() }

    fun allIdle(): Boolean {
        val snapshot = synchronized(lock) { clients.toList() }
        return snapshot.all { it.isIdle() }
    }

    internal fun resetForTests() {
        synchronized(lock) { clients.clear() }
    }
}

internal class CaptureModelLifecycle(
    private val recognizer: Recognizer,
    private val modelRunner: (() -> Unit) -> Unit,
    private val isIdle: () -> Boolean,
) {
    fun start(speechModel: SpeechModel? = null): Long {
        val generation = nextGeneration()
        modelRunner {
            try {
                if (speechModel != null) {
                    recognizer.prewarmWithModel(generation, speechModel)
                } else {
                    recognizer.prewarm(generation)
                }
            } catch (_: UnsatisfiedLinkError) {
            } catch (_: Exception) {
            }
        }
        return generation
    }

    fun cancel(generation: Long) = recognizer.cancel(generation)

    fun trimMemory(respectSharedClients: Boolean = false) = modelRunner {
        if (isIdle() && (!respectSharedClients || CaptureClients.allIdle())) recognizer.release()
    }

    fun release() = recognizer.release()

    companion object {
        private val generations = AtomicLong(0)
        fun nextGeneration(): Long = generations.incrementAndGet()
    }
}
