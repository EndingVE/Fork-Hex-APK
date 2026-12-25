package ly.anoma.hex.typing

import android.content.Context
import java.security.MessageDigest
import ly.anoma.hex.keyboard.SettingsStore
import ly.anoma.hex.keyboard.ThemeSettings
import ly.anoma.hex.speech.Spoken

internal interface TypingConfig {
    val autoCapitalize: Boolean
    val autocorrect: Boolean
    val suggestSwearWords: Boolean
    val spatial: Boolean
    val glideTyping: Boolean
    val learnFromTyping: Boolean
    fun blocked(language: String, original: String, replacement: String): Boolean
    fun undo(language: String, original: String, replacement: String)
}

internal class TypingPreferences(context: Context) : TypingConfig {
    private val prefs = context.getSharedPreferences("typing", Context.MODE_PRIVATE)
    var layout: Spoken?
        get() = Spoken.matching(prefs.getString("layout", null))
        set(value) { prefs.edit().putString("layout", value?.layoutCode).apply() }
    /** Settings › Keyboard › Auto-capitalisation: shift comes on where the field asks for a capital. On by default. */
    override var autoCapitalize: Boolean
        get() = prefs.getBoolean("autoCapitalize", true)
        set(value) { prefs.edit().putBoolean("autoCapitalize", value).apply() }
    override var autocorrect: Boolean
        get() = prefs.getBoolean("autocorrect", true)
        set(value) { prefs.edit().putBoolean("autocorrect", value).apply() }
    override var suggestSwearWords: Boolean
        get() = prefs.getBoolean(SUGGEST_SWEAR_WORDS, false)
        set(value) { prefs.edit().putBoolean(SUGGEST_SWEAR_WORDS, value).apply() }
    override var spatial: Boolean
        get() = prefs.getBoolean("spatial", true)
        set(value) { prefs.edit().putBoolean("spatial", value).apply() }
    override var glideTyping: Boolean
        get() = prefs.getBoolean(GLIDE_TYPING, true)
        set(value) { prefs.edit().putBoolean(GLIDE_TYPING, value).apply() }
    override var learnFromTyping: Boolean
        get() = prefs.getBoolean(LEARN_FROM_TYPING, true)
        set(value) { prefs.edit().putBoolean(LEARN_FROM_TYPING, value).apply() }
    var secondaryLanguage: String
        get() = prefs.getString(SECONDARY_LANGUAGE, SECONDARY_AUTO) ?: SECONDARY_AUTO
        set(value) { prefs.edit().putString(SECONDARY_LANGUAGE, value).apply() }
    var autoExpandSnippets: Boolean
        get() = prefs.getBoolean(AUTO_EXPAND_SNIPPETS, true)
        set(value) { prefs.edit().putBoolean(AUTO_EXPAND_SNIPPETS, value).apply() }
    var showKeyHints: Boolean
        get() = prefs.getBoolean(SHOW_KEY_HINTS, true)
        set(value) { prefs.edit().putBoolean(SHOW_KEY_HINTS, value).apply() }
    var popups: Boolean
        get() = prefs.getBoolean("popups", true)
        set(value) { prefs.edit().putBoolean("popups", value).apply() }
    var haptics: Boolean
        get() = prefs.getBoolean("haptics", true)
        set(value) { prefs.edit().putBoolean("haptics", value).apply() }
    var learnedClearedAt: Long
        get() = prefs.getLong(LEARNED_CLEARED_AT, 0L)
        set(value) { prefs.edit().putLong(LEARNED_CLEARED_AT, value).apply() }
    var quickDataChangedAt: Long
        get() = prefs.getLong(QUICK_DATA_CHANGED_AT, 0L)
        set(value) { prefs.edit().putLong(QUICK_DATA_CHANGED_AT, value).apply() }
    /** Settings › Keyboard › Theme: the look, its opacity level and the private copy of the picture. */
    val theme = ThemeSettings(object : SettingsStore {
        override fun get(key: String) = prefs.getString(key, null)
        override fun set(key: String, value: String?) { prefs.edit().putString(key, value).apply() }
    }) { java.io.File(it).isFile }

    // Remember only explicit rejection of this exact pair in this language; never save typed text.
    private fun pair(language: String, original: String, replacement: String): String {
        val bytes = (language + "\u0000" + original.lowercase() + "\u0000" + replacement.lowercase()).toByteArray()
        return android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes), android.util.Base64.NO_WRAP)
    }
    override fun blocked(language: String, original: String, replacement: String) =
        prefs.getInt(pair(language, original, replacement), 0) >= 2
    override fun undo(language: String, original: String, replacement: String) {
        val key = pair(language, original, replacement)
        prefs.edit().putInt(key, (prefs.getInt(key, 0) + 1).coerceAtMost(2)).apply()
    }
    companion object {
        const val SUGGEST_SWEAR_WORDS = "suggestSwearWords"
        const val GLIDE_TYPING = "glideTyping"
        const val LEARN_FROM_TYPING = "learnFromTyping"
        const val SECONDARY_LANGUAGE = "secondaryLanguage"
        const val AUTO_EXPAND_SNIPPETS = "autoExpandSnippets"
        const val SHOW_KEY_HINTS = "showKeyHints"
        const val SECONDARY_AUTO = "auto"
        const val SECONDARY_NONE = "none"
        const val LEARNED_CLEARED_AT = "learnedClearedAt"
        const val QUICK_DATA_CHANGED_AT = "quickDataChangedAt"

        /** Resolves the effective secondary typing language for [primaryCode] and user [preference]. */
        fun resolveSecondaryLanguage(primaryCode: String, preference: String): String? {
            val primary = primaryCode.trim().lowercase()
            val pref = preference.trim().lowercase()
            return when {
                pref.isEmpty() || pref == SECONDARY_NONE -> null
                pref == SECONDARY_AUTO -> if (primary == "es") "en" else null
                pref == primary -> null
                else -> pref
            }
        }
    }
}
