package ly.anoma.hex.speech

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources

/** A keyboard layout's language: its keys, accents and typing model. Dictation languages are
 * [DictationLanguage]; a language can be dictated without a layout of its own. */
internal enum class Spoken(val code: String, val label: String) {
    English("en", "English"), Spanish("es", "Español"), German("de", "Deutsch"), Norwegian("no", "Norsk"),
    French("fr", "Français"), Italian("it", "Italiano");

    // Whisper calls Bokmål "no"; the keyboard and its model use BCP 47 "nb".
    val layoutCode get() = if (this == Norwegian) "nb" else code
    companion object {
        fun matching(code: String?): Spoken? = when (code) {
            "no", "nb", "nn" -> Norwegian
            else -> entries.firstOrNull { it.code == code }
        }
    }
}

/** What Whisper is asked to transcribe ([code], Whisper's name for it) and the layout the
 * keyboard follows while it is the dictation language, when there is one. */
internal enum class DictationLanguage(val code: String, val label: String, val layout: Spoken?) {
    English("en", "English", Spoken.English), Spanish("es", "Español", Spoken.Spanish),
    German("de", "Deutsch", Spoken.German), Norwegian("no", "Norsk", Spoken.Norwegian);

    companion object {
        fun matching(code: String?): DictationLanguage? = when (code) {
            "no", "nb", "nn" -> Norwegian
            else -> entries.firstOrNull { it.code == code }
        }
        /** Automatic: the keyboard's layout when one is chosen there, as iPhone dictation follows the
         * keyboard's language, else the first of the phone's languages Hex dictates, else English. */
        fun automatic(keyboard: Spoken?, system: List<String>): DictationLanguage =
            entries.firstOrNull { keyboard != null && it.layout == keyboard }
                ?: system.firstNotNullOfOrNull(::matching) ?: English
    }
}

internal data class SpeechOptions(val spoken: DictationLanguage,
                                   val translate: Boolean = false,
                                   val lowercase: Boolean = false, val endWithPeriod: Boolean = true,
                                   val formatLists: Boolean = false, val spokenPunctuation: Boolean = false,
                                   val vocabulary: List<String> = emptyList(),
                                   val aiRewrite: Boolean = false,
                                   val aiModel: String = AiConfig.DEFAULT_MODEL,
                                   val aiInstructions: String = "",
                                   val allowCloudRewrite: Boolean = true,
                                   val aiPreset: AiPreset = AiPreset.Auto,
                                   val editorContext: AiEditorContext = AiEditorContext.General,
                                   val localBeforeCursor: String? = null,
                                   val shareEditorContext: Boolean = false,
                                   val cloudBeforeCursor: String? = null,
                                   val fieldHint: String? = null,
                                   val fieldLabel: String? = null,
                                   val aliases: Map<String, String> = emptyMap(),
                                   val learnedTerms: List<String> = emptyList(),
                                   val styleProfile: String = "",
                                   val bilingualDictation: Boolean = false,
                                   val speechModelSnapshot: SpeechModel? = null)
internal class SpeechPreferences internal constructor(
    private val prefs: SharedPreferences,
    private val typing: SharedPreferences,
    private val keyStore: ApiKeyStore,
) {
    constructor(context: Context) : this(
        prefs = context.getSharedPreferences("speech", Context.MODE_PRIVATE),
        typing = context.getSharedPreferences("typing", Context.MODE_PRIVATE),
        keyStore = AndroidApiKeyStore(context.applicationContext),
    )
    // Null means Automatic; never save the resolved locale over that choice.
    var language: DictationLanguage?
        get() = DictationLanguage.matching(prefs.getString("spoken", null))
        set(value) { prefs.edit().putString("spoken", value?.code).apply() }
    // Keyboard › Keyboard layout when chosen there (null while the layout follows dictation).
    val spoken: DictationLanguage
        get() = language ?: Resources.getSystem().configuration.locales.let { locales ->
            DictationLanguage.automatic(Spoken.matching(typing.getString("layout", null)), (0 until locales.size()).map { locales[it].language })
        }
    var speechModel: SpeechModel?
        get() = SpeechModel.fromId(prefs.getString("speechModel", null))
        set(value) { prefs.edit().putString("speechModel", value?.id).apply() }

    fun effectiveSpeechModel(context: Context): SpeechModel = SpeechModelRouter.defaultSelected(
        speechModel,
        ModelStore.isInstalled(context, SpeechModel.WhisperSmall),
        ModelStore.isInstalled(context, SpeechModel.Orukeet),
        ModelStore.isInstalled(context, SpeechModel.CohereNano),
    )
    var translation: Boolean
        get() = prefs.getBoolean("translation", false)
        set(value) { prefs.edit().putBoolean("translation", value).apply() }
    // Settings › Dictation › Lowercase: everything dictation writes, after local formatting.
    var lowercase: Boolean
        get() = prefs.getBoolean("lowercase", false)
        set(value) { prefs.edit().putBoolean("lowercase", value).apply() }
    // Off, no line ends with a full stop; "?" and "!" stay.
    var endWithPeriod: Boolean
        get() = prefs.getBoolean("endWithPeriod", true)
        set(value) { prefs.edit().putBoolean("endWithPeriod", value).apply() }
    // Say "first, second" or "bullet" for a list (English and Spanish).
    var formatLists: Boolean
        get() = prefs.getBoolean("formatLists", true)
        set(value) { prefs.edit().putBoolean("formatLists", value).apply() }
    // Say "comma" or "question mark" for the mark.
    var spokenPunctuation: Boolean
        get() = prefs.getBoolean("spokenPunctuation", true)
        set(value) { prefs.edit().putBoolean("spokenPunctuation", value).apply() }
    // Custom vocabulary: names and terms spelled your way, kept even while the switch is off.
    var customVocabulary: Boolean
        get() = prefs.getBoolean("customVocabulary", false)
        set(value) { prefs.edit().putBoolean("customVocabulary", value).apply() }
    var vocabularyTerms: List<String>
        get() = prefs.getString("vocabularyTerms", null)?.split('\n').orEmpty().filter(String::isNotEmpty)
        set(value) { prefs.edit().putString("vocabularyTerms", VocabularySpelling.sanitize(value).joinToString("\n")).apply() }
    var aiRewrite: Boolean
        get() = prefs.getBoolean("aiRewrite", false)
        set(value) { prefs.edit().putBoolean("aiRewrite", value).apply() }
    // Off by default: editor text and field metadata stay on the device unless explicitly shared.
    var aiShareEditorContext: Boolean
        get() = prefs.getBoolean("aiShareEditorContext", false)
        set(value) { prefs.edit().putBoolean("aiShareEditorContext", value).apply() }
    var aiPreset: AiPreset
        get() = AiPreset.entries.firstOrNull { it.name == prefs.getString("aiPreset", null) } ?: AiPreset.Auto
        set(value) { prefs.edit().putString("aiPreset", value.name).apply() }
    var aiModel: String
        get() = prefs.getString("aiModel", null)?.trim()?.takeIf { it.isNotEmpty() } ?: AiConfig.DEFAULT_MODEL
        set(value) {
            val clean = value.replace('\n', ' ').replace('\r', ' ').trim().ifEmpty { AiConfig.DEFAULT_MODEL }
            prefs.edit().putString("aiModel", clean).apply()
        }
    var aiInstructions: String
        get() = prefs.getString("aiInstructions", null).orEmpty()
        set(value) { prefs.edit().putString("aiInstructions", value.trim().take(AiConfig.MAX_CUSTOM_INSTRUCTIONS)).apply() }
    var aiCachedModels: List<String>
        get() = prefs.getString("aiCachedModels", null)?.split('\n').orEmpty().map(String::trim).filter(String::isNotEmpty)
        set(value) {
            val clean = value.map(String::trim).filter(String::isNotEmpty).distinct().joinToString("\n")
            prefs.edit().putString("aiCachedModels", clean).apply()
        }
    var aiKeyRevision: Long
        get() = prefs.getLong("aiKeyRevision", 0L)
        private set(value) { prefs.edit().putLong("aiKeyRevision", value).apply() }
    var aiConsolidation: Boolean
        get() = prefs.getBoolean("aiConsolidation", false)
        set(value) { prefs.edit().putBoolean("aiConsolidation", value).apply() }
    var lastConsolidatedAt: Long
        get() = prefs.getLong("lastConsolidatedAt", 0L)
        set(value) { prefs.edit().putLong("lastConsolidatedAt", value).apply() }
    var lastConsolidationFailedAt: Long
        get() = prefs.getLong("lastConsolidationFailedAt", 0L)
        set(value) { prefs.edit().putLong("lastConsolidationFailedAt", value).apply() }
    var lastConsolidatedEventTs: Long
        get() = prefs.getLong("lastConsolidatedEventTs", 0L)
        set(value) { prefs.edit().putLong("lastConsolidatedEventTs", value).apply() }
    var bilingualDictation: Boolean
        get() = prefs.getBoolean("bilingualDictation", false)
        set(value) { prefs.edit().putBoolean("bilingualDictation", value).apply() }
    var vadAutoStopSec: Int
        get() = prefs.getInt("vadAutoStopSec", 0).takeIf { it in VALID_VAD_AUTO_STOP_SECS } ?: 0
        set(value) {
            val clean = value.takeIf { it in VALID_VAD_AUTO_STOP_SECS } ?: 0
            prefs.edit().putInt("vadAutoStopSec", clean).apply()
        }
    var aiPreviewMode: String
        get() = prefs.getString("aiPreviewMode", DEFAULT_AI_PREVIEW_MODE)
            ?.takeIf { it in VALID_AI_PREVIEW_MODES } ?: DEFAULT_AI_PREVIEW_MODE
        set(value) {
            val clean = value.takeIf { it in VALID_AI_PREVIEW_MODES } ?: DEFAULT_AI_PREVIEW_MODE
            prefs.edit().putString("aiPreviewMode", clean).apply()
        }

    fun saveApiKey(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        val persisted = keyStore.writeChecked(trimmed.ifEmpty { null })
        if (!persisted) return false
        if (trimmed.isEmpty() || !keyStore.hasKey()) {
            prefs.edit().putBoolean("aiRewrite", false).putLong("aiKeyRevision", aiKeyRevision + 1L).apply()
        } else {
            aiKeyRevision += 1L
        }
        return true
    }

    fun readApiKey(): String? = keyStore.read()
    fun hasApiKey(): Boolean = keyStore.hasKey()
    fun apiKeyPreview(): String? = keyStore.maskedPreview()

    fun options(
        nextEnglish: Boolean?,
        allowCloudRewrite: Boolean = true,
        editorContext: AiEditorContext = AiEditorContext.General,
        localBeforeCursor: String? = null,
        fieldHint: String? = null,
        fieldLabel: String? = null,
        aliases: Map<String, String> = emptyMap(),
        learnedTerms: List<String> = emptyList(),
        styleProfile: String = "",
    ): SpeechOptions {
        val cloudContextAllowed = aiRewrite && hasApiKey() && allowCloudRewrite && aiShareEditorContext
        val cloudBefore = if (cloudContextAllowed) EditorContextSanitizer.sanitizeBeforeCursor(localBeforeCursor) else null
        val fieldMeta = if (cloudContextAllowed) {
            EditorContextSanitizer.sanitizeFieldMeta(fieldHint, fieldLabel)
        } else {
            null to null
        }
        return SpeechOptions(
            spoken = spoken,
            translate = translation && spoken == DictationLanguage.Spanish && (nextEnglish ?: true),
            lowercase = lowercase,
            endWithPeriod = endWithPeriod,
            formatLists = formatLists,
            spokenPunctuation = spokenPunctuation,
            vocabulary = if (customVocabulary) vocabularyTerms else emptyList(),
            aiRewrite = aiRewrite && hasApiKey() && allowCloudRewrite,
            aiModel = aiModel,
            aiInstructions = aiInstructions,
            allowCloudRewrite = allowCloudRewrite,
            aiPreset = aiPreset,
            editorContext = editorContext,
            localBeforeCursor = localBeforeCursor,
            shareEditorContext = aiShareEditorContext,
            cloudBeforeCursor = cloudBefore,
            fieldHint = fieldMeta.first,
            fieldLabel = fieldMeta.second,
            aliases = aliases,
            learnedTerms = learnedTerms,
            styleProfile = if (cloudContextAllowed) styleProfile else "",
            bilingualDictation = bilingualDictation,
        )
    }

    companion object {
        internal const val DEFAULT_AI_PREVIEW_MODE = "smart"
        internal val VALID_AI_PREVIEW_MODES = setOf("smart", "always", "direct")
        internal val VALID_VAD_AUTO_STOP_SECS = setOf(0, 2, 3, 4)
    }
}
