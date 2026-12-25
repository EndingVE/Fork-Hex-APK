package ly.anoma.hex.sensory

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import java.util.concurrent.ConcurrentHashMap

/** Semantic role of a keyboard key used to differentiate haptics and synthesized sounds. */
enum class KeyRole {
    Letter,
    Modifier,
    Space,
    Enter,
    Delete,
    WordDelete,
    LongPress,
    Emoji,
    Action,
}

/** Single primitive step inside a [HapticStepSpec] composition. */
data class HapticPrimitive(
    val primitiveId: Int,
    val scale: Float,
    val delayMs: Int = 0,
)

/** Planned haptic composition and view-level fallback constant for a key event. */
data class HapticStepSpec(
    val enabled: Boolean,
    val primitives: List<HapticPrimitive>,
    val fallbackFeedbackConstant: Int,
) {
    val primaryScale: Float get() = primitives.firstOrNull()?.scale ?: 0f
}

/** Pure JVM planner mapping [KeyRole] and [HapticIntensity] to primitive vibration specs. */
object HapticPlanner {
    private const val MIN_SCALE = 0.05f
    private const val MAX_SCALE = 1.0f

    fun plan(role: KeyRole, intensity: HapticIntensity): HapticStepSpec {
        if (intensity == HapticIntensity.Off) {
            return HapticStepSpec(
                enabled = false,
                primitives = emptyList(),
                fallbackFeedbackConstant = HapticFeedbackConstants.KEYBOARD_TAP,
            )
        }

        val fallback = if (role == KeyRole.LongPress) {
            HapticFeedbackConstants.LONG_PRESS
        } else {
            HapticFeedbackConstants.KEYBOARD_TAP
        }

        val primitives = when (role) {
            KeyRole.WordDelete -> listOf(
                HapticPrimitive(
                    primitiveId = VibrationEffect.Composition.PRIMITIVE_TICK,
                    scale = clampScale(0.65f * intensity.scale),
                    delayMs = 0,
                ),
                HapticPrimitive(
                    primitiveId = VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    scale = clampScale(0.85f * intensity.scale),
                    delayMs = 28,
                ),
            )
            else -> {
                val (primitiveId, roleGain) = when (role) {
                    KeyRole.Letter -> VibrationEffect.Composition.PRIMITIVE_TICK to 0.62f
                    KeyRole.Emoji -> VibrationEffect.Composition.PRIMITIVE_TICK to 0.68f
                    KeyRole.Delete -> VibrationEffect.Composition.PRIMITIVE_TICK to 0.72f
                    KeyRole.Modifier -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK to 0.78f
                    KeyRole.Space -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK to 0.85f
                    KeyRole.Enter -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK to 0.95f
                    KeyRole.Action -> VibrationEffect.Composition.PRIMITIVE_CLICK to 0.88f
                    KeyRole.LongPress -> VibrationEffect.Composition.PRIMITIVE_CLICK to 0.92f
                    KeyRole.WordDelete -> error("Handled above")
                }
                listOf(
                    HapticPrimitive(
                        primitiveId = primitiveId,
                        scale = clampScale(roleGain * intensity.scale),
                        delayMs = 0,
                    ),
                )
            }
        }

        return HapticStepSpec(
            enabled = true,
            primitives = primitives,
            fallbackFeedbackConstant = fallback,
        )
    }

    fun clampScale(value: Float): Float = value.coerceIn(MIN_SCALE, MAX_SCALE)

    internal fun resolvePrimitiveId(
        requested: Int,
        tickSupported: Boolean,
        lowTickSupported: Boolean,
        clickSupported: Boolean,
    ): Int? = when (requested) {
        VibrationEffect.Composition.PRIMITIVE_LOW_TICK -> when {
            lowTickSupported -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
            tickSupported -> VibrationEffect.Composition.PRIMITIVE_TICK
            else -> null
        }
        VibrationEffect.Composition.PRIMITIVE_TICK ->
            if (tickSupported) VibrationEffect.Composition.PRIMITIVE_TICK else null
        VibrationEffect.Composition.PRIMITIVE_CLICK -> when {
            clickSupported -> VibrationEffect.Composition.PRIMITIVE_CLICK
            tickSupported -> VibrationEffect.Composition.PRIMITIVE_TICK
            else -> null
        }
        else -> null
    }

    internal fun fallbackOneShotDurationMs(role: KeyRole): Long = when (role) {
        KeyRole.WordDelete -> 22L
        KeyRole.LongPress, KeyRole.Action, KeyRole.Enter -> 18L
        KeyRole.Space, KeyRole.Modifier, KeyRole.Delete -> 14L
        KeyRole.Letter, KeyRole.Emoji -> 10L
    }

    internal fun fallbackOneShotAmplitude(scale: Float, hasAmplitudeControl: Boolean): Int =
        if (hasAmplitudeControl) {
            (scale * 255f).toInt().coerceIn(1, 255)
        } else {
            VibrationEffect.DEFAULT_AMPLITUDE
        }
}

/**
 * Executes low-latency haptic feedback for IME keys using API 31+ vibration primitives
 * with automatic fallback to [View.performHapticFeedback] when primitives or permission are unavailable.
 */
class HapticEngine(context: Context) {
    private data class EffectKey(val role: KeyRole, val intensity: HapticIntensity)

    private val vibrator: Vibrator? = runCatching {
        context.applicationContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
    }.getOrNull()

    // USAGE_IME_FEEDBACK is @SystemApi (absent from public SDK); USAGE_TOUCH covers virtual IME key presses.
    private val vibrationAttributes: VibrationAttributes? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)
        } else {
            null
        }
    }

    private val legacyAudioAttributes: AudioAttributes by lazy(LazyThreadSafetyMode.PUBLICATION) {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    private val effectCache = ConcurrentHashMap<EffectKey, VibrationEffect>()

    private data class VibratorCapabilities(
        val hasVibrator: Boolean,
        val tickSupported: Boolean,
        val lowTickSupported: Boolean,
        val clickSupported: Boolean,
        val hasAmplitudeControl: Boolean,
    )

    private val capabilities: VibratorCapabilities by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val v = vibrator ?: return@lazy VibratorCapabilities(false, false, false, false, false)
        runCatching {
            if (!v.hasVibrator()) return@runCatching VibratorCapabilities(false, false, false, false, false)
            val support = v.arePrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_TICK,
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                VibrationEffect.Composition.PRIMITIVE_CLICK,
            )
            VibratorCapabilities(
                hasVibrator = true,
                tickSupported = support.getOrElse(0) { false },
                lowTickSupported = support.getOrElse(1) { false },
                clickSupported = support.getOrElse(2) { false },
                hasAmplitudeControl = v.hasAmplitudeControl(),
            )
        }.getOrDefault(VibratorCapabilities(false, false, false, false, false))
    }

    @Volatile
    private var permissionDenied = false

    fun perform(
        view: View?,
        role: KeyRole,
        intensity: HapticIntensity,
        enabled: Boolean,
        fallbackConstant: Int? = null,
    ) {
        if (!enabled || intensity == HapticIntensity.Off) return

        val spec = HapticPlanner.plan(role, intensity)
        if (!spec.enabled) return
        val fallback = fallbackConstant ?: spec.fallbackFeedbackConstant

        val activeVibrator = vibrator
        val caps = capabilities
        if (intensity == HapticIntensity.System ||
            !caps.hasVibrator ||
            permissionDenied ||
            activeVibrator == null
        ) {
            view?.performHapticFeedback(fallback)
            return
        }

        try {
            val effect = effectCache.getOrPut(EffectKey(role, intensity)) {
                val resolved = spec.primitives.map { step ->
                    HapticPlanner.resolvePrimitiveId(
                        requested = step.primitiveId,
                        tickSupported = caps.tickSupported,
                        lowTickSupported = caps.lowTickSupported,
                        clickSupported = caps.clickSupported,
                    )?.let { resolvedId -> step.copy(primitiveId = resolvedId) }
                }
                if (resolved.all { it != null }) {
                    val composition = VibrationEffect.startComposition()
                    for (step in resolved) {
                        step!!
                        composition.addPrimitive(step.primitiveId, step.scale, step.delayMs)
                    }
                    composition.compose()
                } else {
                    VibrationEffect.createOneShot(
                        HapticPlanner.fallbackOneShotDurationMs(role),
                        HapticPlanner.fallbackOneShotAmplitude(spec.primaryScale, caps.hasAmplitudeControl),
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activeVibrator.vibrate(effect, vibrationAttributes!!)
            } else {
                @Suppress("DEPRECATION")
                activeVibrator.vibrate(effect, legacyAudioAttributes)
            }
        } catch (_: SecurityException) {
            // VIBRATE permission may be absent in host manifests; avoid repeating failing Binder IPC.
            permissionDenied = true
            view?.performHapticFeedback(fallback)
        } catch (_: Throwable) {
            view?.performHapticFeedback(fallback)
        }
    }
}
