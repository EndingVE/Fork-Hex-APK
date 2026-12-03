package ly.anoma.hex.speech

import java.io.File

internal object PerformanceCores {
    @Volatile private var cached: Int? = null

    fun count(): Int {
        cached?.let { return it }
        val chosen = choose(readMaxFrequencies(), Runtime.getRuntime().availableProcessors())
        cached = chosen
        return chosen
    }

    internal fun choose(maxFrequencies: List<Long>, availableProcessors: Int): Int {
        if (maxFrequencies.isEmpty()) return availableProcessors.coerceIn(2, 4)
        val minimum = maxFrequencies.minOrNull() ?: return availableProcessors.coerceIn(2, 4)
        val fast = maxFrequencies.count { it > minimum }
        return (if (fast > 0) fast else availableProcessors).coerceIn(2, 4)
    }

    private fun readMaxFrequencies(): List<Long> = try {
        File("/sys/devices/system/cpu").listFiles()
            ?.filter { it.name.matches(Regex("cpu\\d+")) }
            ?.mapNotNull { cpu ->
                try {
                    File(cpu, "cpufreq/cpuinfo_max_freq").readText().trim().toLongOrNull()?.takeIf { it > 0 }
                } catch (_: Exception) {
                    null
                }
            }
            .orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    internal fun resetForTests() {
        cached = null
    }
}
