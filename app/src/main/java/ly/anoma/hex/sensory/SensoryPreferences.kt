package ly.anoma.hex.sensory

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.os.Build
import android.widget.TextView
import java.util.concurrent.ConcurrentHashMap
import ly.anoma.hex.R

/** Tactile vibration strength options persisted in [SensoryPreferences]. */
enum class HapticIntensity(val id: String, val label: String, val scale: Float) {
    Off("off", "Off", 0f),
    System("system", "System", 0.55f),
    Light("light", "Light", 0.35f),
    Medium("medium", "Medium", 0.65f),
    Strong("strong", "Strong", 1.0f);

    companion object {
        fun fromId(id: String?): HapticIntensity =
            entries.firstOrNull { it.id == id } ?: Medium
    }
}

/** Key sound profiles persisted in [SensoryPreferences]. */
enum class SoundProfile(val id: String, val label: String) {
    Off("off", "Off"),
    System("system", "System"),
    Thock("thock", "Thock"),
    SoftClick("soft_click", "Soft Click"),
    Typewriter("typewriter", "Typewriter");

    companion object {
        fun fromId(id: String?): SoundProfile =
            entries.firstOrNull { it.id == id } ?: Off
    }
}

/** Keycap label typeface families persisted in [SensoryPreferences]. */
enum class KeyFont(val id: String, val label: String) {
    Inter("inter", "Inter"),
    Rounded("rounded", "Rounded"),
    Mono("mono", "Mono"),
    System("system", "System");

    companion object {
        fun fromId(id: String?): KeyFont =
            entries.firstOrNull { it.id == id } ?: Inter
    }
}

/** Keyboard horizontal alignment modes persisted in [SensoryPreferences]. */
enum class OneHandedMode(val id: String, val label: String) {
    Off("off", "Full width"),
    Left("left", "Left"),
    Right("right", "Right");

    companion object {
        fun fromId(id: String?): OneHandedMode =
            entries.firstOrNull { it.id == id } ?: Off
    }
}

/**
 * Persists tactile, audio, typography, and layout preferences for the keyboard.
 * Backed by [SharedPreferences] so both IME views and unit tests share one contract.
 */
class SensoryPreferences(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    @Volatile private var cachedHapticIntensity = HapticIntensity.fromId(prefs.getString(KEY_HAPTIC_INTENSITY, null))
    @Volatile private var cachedSoundProfile = SoundProfile.fromId(prefs.getString(KEY_SOUND_PROFILE, null))
    @Volatile private var cachedSoundVolume = sanitizeVolume(prefs.getFloat(KEY_SOUND_VOLUME, DEFAULT_SOUND_VOLUME))
    @Volatile private var cachedLiquidGlassEnabled = prefs.getBoolean(KEY_LIQUID_GLASS, true)
    @Volatile private var cachedKeySpringEnabled = prefs.getBoolean(KEY_KEY_SPRING, true)
    @Volatile private var cachedKeyFont = KeyFont.fromId(prefs.getString(KEY_KEY_FONT, null))
    @Volatile private var cachedNumberRowEnabled = prefs.getBoolean(KEY_NUMBER_ROW, false)
    @Volatile private var cachedOneHandedMode = OneHandedMode.fromId(prefs.getString(KEY_ONE_HANDED_MODE, null))

    // Held strongly because SharedPreferences stores listeners weakly.
    private val changeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            KEY_HAPTIC_INTENSITY -> cachedHapticIntensity = HapticIntensity.fromId(prefs.getString(KEY_HAPTIC_INTENSITY, null))
            KEY_SOUND_PROFILE -> cachedSoundProfile = SoundProfile.fromId(prefs.getString(KEY_SOUND_PROFILE, null))
            KEY_SOUND_VOLUME -> cachedSoundVolume = sanitizeVolume(prefs.getFloat(KEY_SOUND_VOLUME, DEFAULT_SOUND_VOLUME))
            KEY_LIQUID_GLASS -> cachedLiquidGlassEnabled = prefs.getBoolean(KEY_LIQUID_GLASS, true)
            KEY_KEY_SPRING -> cachedKeySpringEnabled = prefs.getBoolean(KEY_KEY_SPRING, true)
            KEY_KEY_FONT -> cachedKeyFont = KeyFont.fromId(prefs.getString(KEY_KEY_FONT, null))
            KEY_NUMBER_ROW -> cachedNumberRowEnabled = prefs.getBoolean(KEY_NUMBER_ROW, false)
            KEY_ONE_HANDED_MODE -> cachedOneHandedMode = OneHandedMode.fromId(prefs.getString(KEY_ONE_HANDED_MODE, null))
            null -> refresh()
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(changeListener)
    }

    fun refresh() {
        cachedHapticIntensity = HapticIntensity.fromId(prefs.getString(KEY_HAPTIC_INTENSITY, null))
        cachedSoundProfile = SoundProfile.fromId(prefs.getString(KEY_SOUND_PROFILE, null))
        cachedSoundVolume = sanitizeVolume(prefs.getFloat(KEY_SOUND_VOLUME, DEFAULT_SOUND_VOLUME))
        cachedLiquidGlassEnabled = prefs.getBoolean(KEY_LIQUID_GLASS, true)
        cachedKeySpringEnabled = prefs.getBoolean(KEY_KEY_SPRING, true)
        cachedKeyFont = KeyFont.fromId(prefs.getString(KEY_KEY_FONT, null))
        cachedNumberRowEnabled = prefs.getBoolean(KEY_NUMBER_ROW, false)
        cachedOneHandedMode = OneHandedMode.fromId(prefs.getString(KEY_ONE_HANDED_MODE, null))
    }

    var hapticIntensity: HapticIntensity
        get() = cachedHapticIntensity
        set(value) {
            cachedHapticIntensity = value
            prefs.edit().putString(KEY_HAPTIC_INTENSITY, value.id).apply()
        }

    var soundProfile: SoundProfile
        get() = cachedSoundProfile
        set(value) {
            cachedSoundProfile = value
            prefs.edit().putString(KEY_SOUND_PROFILE, value.id).apply()
        }

    var soundVolume: Float
        get() = cachedSoundVolume
        set(value) {
            val sanitized = sanitizeVolume(value)
            cachedSoundVolume = sanitized
            prefs.edit().putFloat(KEY_SOUND_VOLUME, sanitized).apply()
        }

    var liquidGlassEnabled: Boolean
        get() = cachedLiquidGlassEnabled
        set(value) {
            cachedLiquidGlassEnabled = value
            prefs.edit().putBoolean(KEY_LIQUID_GLASS, value).apply()
        }

    var keySpringEnabled: Boolean
        get() = cachedKeySpringEnabled
        set(value) {
            cachedKeySpringEnabled = value
            prefs.edit().putBoolean(KEY_KEY_SPRING, value).apply()
        }

    var keyFont: KeyFont
        get() = cachedKeyFont
        set(value) {
            cachedKeyFont = value
            prefs.edit().putString(KEY_KEY_FONT, value.id).apply()
        }

    var numberRowEnabled: Boolean
        get() = cachedNumberRowEnabled
        set(value) {
            cachedNumberRowEnabled = value
            prefs.edit().putBoolean(KEY_NUMBER_ROW, value).apply()
        }

    var oneHandedMode: OneHandedMode
        get() = cachedOneHandedMode
        set(value) {
            cachedOneHandedMode = value
            prefs.edit().putString(KEY_ONE_HANDED_MODE, value.id).apply()
        }

    /** Captures only visual and layout-affecting preferences for efficient IME view invalidation. */
    val signature: String
        get() = listOf(
            keyFont.id,
            liquidGlassEnabled,
            keySpringEnabled,
            numberRowEnabled,
            oneHandedMode.id,
        ).joinToString("|")

    private fun sanitizeVolume(raw: Float): Float =
        if (raw.isNaN()) DEFAULT_SOUND_VOLUME else raw.coerceIn(MIN_SOUND_VOLUME, MAX_SOUND_VOLUME)

    companion object {
        const val PREFS_NAME = "sensory_prefs"
        const val MIN_SOUND_VOLUME = 0.1f
        const val MAX_SOUND_VOLUME = 1.0f
        const val DEFAULT_SOUND_VOLUME = 0.55f

        const val KEY_HAPTIC_INTENSITY = "haptic_intensity"
        const val KEY_SOUND_PROFILE = "sound_profile"
        const val KEY_SOUND_VOLUME = "sound_volume"
        const val KEY_LIQUID_GLASS = "liquid_glass_enabled"
        const val KEY_KEY_SPRING = "key_spring_enabled"
        const val KEY_KEY_FONT = "key_font"
        const val KEY_NUMBER_ROW = "number_row_enabled"
        const val KEY_ONE_HANDED_MODE = "one_handed_mode"

        val KEYS: Set<String> = setOf(
            KEY_HAPTIC_INTENSITY,
            KEY_SOUND_PROFILE,
            KEY_SOUND_VOLUME,
            KEY_LIQUID_GLASS,
            KEY_KEY_SPRING,
            KEY_KEY_FONT,
            KEY_NUMBER_ROW,
            KEY_ONE_HANDED_MODE,
        )
    }
}

/** Resolves and caches [Typeface] instances for [KeyFont] selections across weights. */
object KeyFontResolver {
    private data class CacheKey(val font: KeyFont, val weight: Int)

    private val cache = ConcurrentHashMap<CacheKey, Typeface>()

    @Volatile
    private var interBase: Typeface? = null

    @Volatile
    private var roundedBase: Typeface? = null

    fun typeface(context: Context, font: KeyFont, weight: Int = 400): Typeface {
        val clampedWeight = weight.coerceIn(1, 1000)
        return cache.getOrPut(CacheKey(font, clampedWeight)) {
            val base = when (font) {
                KeyFont.Inter -> resolveInterBase(context)
                KeyFont.Rounded -> resolveRoundedBase()
                KeyFont.Mono -> Typeface.MONOSPACE
                KeyFont.System -> Typeface.DEFAULT
            }
            weighted(base, clampedWeight)
        }
    }

    /** Applies the resolved typeface and matching OpenType variation settings to [view]. */
    fun apply(view: TextView, font: KeyFont, weight: Int = 400) {
        val clampedWeight = weight.coerceIn(1, 1000)
        view.typeface = typeface(view.context, font, clampedWeight)
        if (font == KeyFont.Inter) {
            view.fontVariationSettings = "'wght' $clampedWeight, 'opsz' 14"
            view.fontFeatureSettings = "tnum"
        } else {
            view.fontVariationSettings = null
            view.fontFeatureSettings = null
        }
    }

    private fun resolveInterBase(context: Context): Typeface {
        interBase?.let { return it }
        val loaded = runCatching {
            context.applicationContext.resources.getFont(R.font.inter_variable)
        }.getOrElse { Typeface.DEFAULT }
        interBase = loaded
        return loaded
    }

    private fun resolveRoundedBase(): Typeface {
        roundedBase?.let { return it }
        val loaded = runCatching {
            Typeface.create("sans-serif-rounded", Typeface.NORMAL)
        }.getOrElse { Typeface.SANS_SERIF }
        roundedBase = loaded
        return loaded
    }

    private fun weighted(base: Typeface, weight: Int): Typeface =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { Typeface.create(base, weight, false) }.getOrElse { base }
        } else {
            val style = if (weight >= 600) Typeface.BOLD else Typeface.NORMAL
            Typeface.create(base, style)
        }
}
