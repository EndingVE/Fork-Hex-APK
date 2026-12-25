package ly.anoma.hex.emoji

import android.content.Context
import android.content.SharedPreferences
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal class EmojiPreferences internal constructor(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    @Volatile
    private var cachedSkinTones: Map<String, String>? = null

    // Held strongly because SharedPreferences stores listeners weakly.
    private val changeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KEY_SKIN_TONES || key == null) {
            cachedSkinTones = null
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(changeListener)
    }

    var selectedPack: EmojiPack
        get() = EmojiPack.fromId(prefs.getString(KEY_SELECTED_PACK, null)) ?: EmojiPack.System
        set(value) {
            prefs.edit().putString(KEY_SELECTED_PACK, value.id).apply()
        }

    var gridColumns: Int
        get() = snapColumns(prefs.getInt(KEY_GRID_COLUMNS, DEFAULT_GRID_COLUMNS))
        set(value) {
            prefs.edit().putInt(KEY_GRID_COLUMNS, snapColumns(value)).apply()
        }

    var emojiSizeSp: Float
        get() = sanitizeSize(prefs.getFloat(KEY_EMOJI_SIZE_SP, DEFAULT_EMOJI_SIZE_SP))
        set(value) {
            prefs.edit().putFloat(KEY_EMOJI_SIZE_SP, sanitizeSize(value)).apply()
        }

    var kitchenEnabled: Boolean
        get() = prefs.getBoolean(KEY_KITCHEN_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_KITCHEN_ENABLED, value).apply()
        }

    fun preferredSkinTone(baseEmoji: String): String? {
        if (baseEmoji.isEmpty()) return null
        return loadSkinTones()[baseEmoji]
    }

    fun setPreferredSkinTone(baseEmoji: String, variant: String) {
        if (baseEmoji.isEmpty() || variant.isEmpty()) return
        val updated = loadSkinTones().toMutableMap()
        updated[baseEmoji] = variant
        val encoded = updated.entries.joinToString("\n") { (k, v) ->
            "${encode(k)}=${encode(v)}"
        }
        cachedSkinTones = null
        prefs.edit().putString(KEY_SKIN_TONES, encoded).apply()
    }

    val favorites: List<String>
        get() {
            val raw = prefs.getString(KEY_FAVORITES, null) ?: return emptyList()
            if (raw.isEmpty()) return emptyList()
            return raw.split('\n')
                .asSequence()
                .filter { it.isNotEmpty() }
                .mapNotNull { decode(it) }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(MAX_FAVORITES)
                .toList()
        }

    fun toggleFavorite(emoji: String): Boolean {
        if (emoji.isEmpty()) return false
        val current = favorites.toMutableList()
        val nowFavorite: Boolean
        val updated = if (current.remove(emoji)) {
            nowFavorite = false
            current
        } else {
            nowFavorite = true
            (listOf(emoji) + current).take(MAX_FAVORITES)
        }
        val encoded = updated.joinToString("\n") { encode(it) }
        prefs.edit().putString(KEY_FAVORITES, encoded).apply()
        return nowFavorite
    }

    fun isFavorite(emoji: String): Boolean = emoji.isNotEmpty() && emoji in favorites

    private fun loadSkinTones(): Map<String, String> {
        cachedSkinTones?.let { return it }
        val raw = prefs.getString(KEY_SKIN_TONES, null) ?: run {
            return emptyMap<String, String>().also { cachedSkinTones = it }
        }
        if (raw.isEmpty()) {
            return emptyMap<String, String>().also { cachedSkinTones = it }
        }
        val map = LinkedHashMap<String, String>()
        for (line in raw.split('\n')) {
            if (line.isEmpty()) continue
            val sep = line.indexOf('=')
            if (sep <= 0) continue
            val key = decode(line.substring(0, sep)) ?: continue
            val value = decode(line.substring(sep + 1)) ?: continue
            if (key.isNotEmpty() && value.isNotEmpty()) {
                map[key] = value
            }
        }
        cachedSkinTones = map
        return map
    }

    companion object {
        const val PREFS_NAME = "emoji_prefs"
        const val KEY_SELECTED_PACK = "selected_pack"
        const val KEY_GRID_COLUMNS = "grid_columns"
        const val KEY_EMOJI_SIZE_SP = "emoji_size_sp"
        const val KEY_KITCHEN_ENABLED = "kitchen_enabled"
        const val KEY_SKIN_TONES = "skin_tones"
        const val KEY_FAVORITES = "favorites"

        const val DEFAULT_GRID_COLUMNS = 7
        const val MIN_GRID_COLUMNS = 6
        const val MAX_GRID_COLUMNS = 8

        const val DEFAULT_EMOJI_SIZE_SP = 31f
        const val MIN_EMOJI_SIZE_SP = 26f
        const val MAX_EMOJI_SIZE_SP = 34f

        const val MAX_FAVORITES = 32

        val KEYS = setOf(
            KEY_SELECTED_PACK,
            KEY_GRID_COLUMNS,
            KEY_EMOJI_SIZE_SP,
            KEY_KITCHEN_ENABLED,
            KEY_SKIN_TONES,
            KEY_FAVORITES,
        )

        internal fun snapColumns(value: Int): Int = when {
            value <= MIN_GRID_COLUMNS -> MIN_GRID_COLUMNS
            value >= MAX_GRID_COLUMNS -> MAX_GRID_COLUMNS
            else -> DEFAULT_GRID_COLUMNS
        }

        internal fun sanitizeSize(value: Float): Float =
            if (value.isNaN()) DEFAULT_EMOJI_SIZE_SP else value.coerceIn(MIN_EMOJI_SIZE_SP, MAX_EMOJI_SIZE_SP)

        private fun encode(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name())

        private fun decode(value: String): String? =
            runCatching { URLDecoder.decode(value, StandardCharsets.UTF_8.name()) }.getOrNull()
    }
}
