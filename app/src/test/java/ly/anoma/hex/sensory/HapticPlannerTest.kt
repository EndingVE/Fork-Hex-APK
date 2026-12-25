package ly.anoma.hex.sensory

import android.os.VibrationEffect
import android.view.HapticFeedbackConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HapticPlannerTest {
    @Test
    fun offIntensityProducesDisabledEmptyPlan() {
        for (role in KeyRole.entries) {
            val spec = HapticPlanner.plan(role, HapticIntensity.Off)
            assertFalse("Off must disable $role", spec.enabled)
            assertTrue(spec.primitives.isEmpty())
            assertEquals(0f, spec.primaryScale, 0f)
        }
    }

    @Test
    fun allActiveIntensitiesClampAmplitudesWithinBounds() {
        val activeIntensities = listOf(
            HapticIntensity.System,
            HapticIntensity.Light,
            HapticIntensity.Medium,
            HapticIntensity.Strong,
        )
        for (intensity in activeIntensities) {
            for (role in KeyRole.entries) {
                val spec = HapticPlanner.plan(role, intensity)
                assertTrue(spec.enabled)
                assertTrue(spec.primitives.isNotEmpty())
                for (primitive in spec.primitives) {
                    assertTrue(
                        "Scale out of bounds for $role / $intensity: ${primitive.scale}",
                        primitive.scale in 0.05f..1.0f,
                    )
                }
            }
        }
    }

    @Test
    fun distinctPrimitiveTypesMatchKeyRoleFamilies() {
        val intensity = HapticIntensity.Medium

        assertEquals(
            VibrationEffect.Composition.PRIMITIVE_TICK,
            HapticPlanner.plan(KeyRole.Letter, intensity).primitives.single().primitiveId,
        )
        assertEquals(
            VibrationEffect.Composition.PRIMITIVE_TICK,
            HapticPlanner.plan(KeyRole.Emoji, intensity).primitives.single().primitiveId,
        )
        assertEquals(
            VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
            HapticPlanner.plan(KeyRole.Space, intensity).primitives.single().primitiveId,
        )
        assertEquals(
            VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
            HapticPlanner.plan(KeyRole.Enter, intensity).primitives.single().primitiveId,
        )
        assertEquals(
            VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
            HapticPlanner.plan(KeyRole.Modifier, intensity).primitives.single().primitiveId,
        )
        assertEquals(
            VibrationEffect.Composition.PRIMITIVE_CLICK,
            HapticPlanner.plan(KeyRole.LongPress, intensity).primitives.single().primitiveId,
        )
        assertEquals(
            VibrationEffect.Composition.PRIMITIVE_CLICK,
            HapticPlanner.plan(KeyRole.Action, intensity).primitives.single().primitiveId,
        )

        val wordDelete = HapticPlanner.plan(KeyRole.WordDelete, intensity)
        assertEquals(2, wordDelete.primitives.size)
        assertEquals(0, wordDelete.primitives[0].delayMs)
        assertTrue(wordDelete.primitives[1].delayMs > 0)
        assertNotEquals(
            HapticPlanner.plan(KeyRole.Letter, intensity).primitives.single().primitiveId,
            HapticPlanner.plan(KeyRole.Space, intensity).primitives.single().primitiveId,
        )
    }

    @Test
    fun amplitudesIncreaseStrictlyFromLightToMediumToStrong() {
        for (role in KeyRole.entries) {
            val light = HapticPlanner.plan(role, HapticIntensity.Light).primaryScale
            val medium = HapticPlanner.plan(role, HapticIntensity.Medium).primaryScale
            val strong = HapticPlanner.plan(role, HapticIntensity.Strong).primaryScale
            assertTrue("Expected light ($light) < medium ($medium) for $role", light < medium)
            assertTrue("Expected medium ($medium) < strong ($strong) for $role", medium < strong)
        }
    }

    @Test
    fun fallbackConstantsDifferentiateLongPressFromTap() {
        assertEquals(
            HapticFeedbackConstants.LONG_PRESS,
            HapticPlanner.plan(KeyRole.LongPress, HapticIntensity.System).fallbackFeedbackConstant,
        )
        assertEquals(
            HapticFeedbackConstants.KEYBOARD_TAP,
            HapticPlanner.plan(KeyRole.Letter, HapticIntensity.System).fallbackFeedbackConstant,
        )
        assertEquals(
            HapticFeedbackConstants.KEYBOARD_TAP,
            HapticPlanner.plan(KeyRole.Space, HapticIntensity.System).fallbackFeedbackConstant,
        )
    }

    @Test
    fun primitiveFallbackDegradesLowTickToTickOrNull() {
        assertEquals(
            VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
            HapticPlanner.resolvePrimitiveId(
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                tickSupported = true,
                lowTickSupported = true,
                clickSupported = true,
            ),
        )
        assertEquals(
            VibrationEffect.Composition.PRIMITIVE_TICK,
            HapticPlanner.resolvePrimitiveId(
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                tickSupported = true,
                lowTickSupported = false,
                clickSupported = false,
            ),
        )
        assertEquals(
            null,
            HapticPlanner.resolvePrimitiveId(
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                tickSupported = false,
                lowTickSupported = false,
                clickSupported = false,
            ),
        )
        assertEquals(
            VibrationEffect.Composition.PRIMITIVE_TICK,
            HapticPlanner.resolvePrimitiveId(
                VibrationEffect.Composition.PRIMITIVE_CLICK,
                tickSupported = true,
                lowTickSupported = false,
                clickSupported = false,
            ),
        )
        assertEquals(
            128,
            HapticPlanner.fallbackOneShotAmplitude(0.502f, hasAmplitudeControl = true),
        )
        assertEquals(
            VibrationEffect.DEFAULT_AMPLITUDE,
            HapticPlanner.fallbackOneShotAmplitude(0.5f, hasAmplitudeControl = false),
        )
    }
}
