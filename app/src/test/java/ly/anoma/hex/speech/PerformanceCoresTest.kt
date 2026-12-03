package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Test

class PerformanceCoresTest {
    @Test fun missingTopologyFallsBackToTheRuntimeCountClampedBetweenTwoAndFour() {
        assertEquals(4, PerformanceCores.choose(emptyList(), 8))
        assertEquals(2, PerformanceCores.choose(emptyList(), 1))
    }

    @Test fun coresAboveTheSlowestClusterArePerformanceCores() {
        val s22 = listOf(1_800_000L, 1_800_000L, 1_800_000L, 1_800_000L,
            2_500_000L, 2_500_000L, 2_500_000L, 3_000_000L)
        assertEquals(4, PerformanceCores.choose(s22, 8))
    }

    @Test fun thePerformanceCountIsClampedBetweenTwoAndFour() {
        assertEquals(2, PerformanceCores.choose(listOf(1_000_000L, 2_000_000L), 2))
        assertEquals(4, PerformanceCores.choose(listOf(1_000_000L, 2_000_000L, 2_000_000L,
            2_000_000L, 2_000_000L, 2_000_000L, 2_000_000L, 2_000_000L), 8))
    }

    @Test fun homogeneousCoresFallBackToAvailableProcessorsClamped() {
        val uniform = List(8) { 2_000_000L }
        assertEquals(4, PerformanceCores.choose(uniform, 8))
    }
}
