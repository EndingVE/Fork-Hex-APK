package ly.anoma.hex.speech

import android.text.InputType
import android.view.inputmethod.EditorInfo
import java.util.Locale

internal enum class AiPreset(val label: String, val summary: String) {
    Auto("Context (Auto)", "Adapts tone and paragraphs to the active app"),
    Structured("Clean & Paragraphs", "Restructures speech with clear paragraph breaks"),
    Checklist("Notes & Checklist", "Actionable - [ ] tasks and concise - bullets"),
    Message("Quick Message", "Crisp, natural chat without fillers"),
    Email("Email / Formal", "Polite, structured paragraphs for email"),
    Prompt("AI Prompt", "Clear goals, bullets and specs for AI"),
}

internal enum class AiEditorContext { Chat, Email, Notes, Prompt, SingleLine, General }

internal object EditorContextClassifier {
    fun classify(info: EditorInfo?): AiEditorContext =
        if (info == null) AiEditorContext.General else classify(info.packageName, info.inputType, info.imeOptions)

    fun classify(packageName: String?, inputType: Int, imeOptions: Int): AiEditorContext {
        val klass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val action = imeOptions and EditorInfo.IME_MASK_ACTION
        val isText = klass == InputType.TYPE_CLASS_TEXT
        val isMultiline = isText &&
            (inputType and (InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE)) != 0

        if (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_GO ||
            isText && variation in setOf(
                InputType.TYPE_TEXT_VARIATION_URI,
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_FILTER,
                InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT,
            ) ||
            klass in setOf(InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME) ||
            isText && !isMultiline
        ) return AiEditorContext.SingleLine

        val pkg = packageName?.trim()?.lowercase(Locale.ROOT)
        when (pkg) {
            "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "org.telegram.messenger.web",
            "org.thunderdog.challegram", "org.thoughtcrime.securesms", "com.slack", "com.discord",
            "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.facebook.orca",
            "com.instagram.android", "com.microsoft.teams" -> return AiEditorContext.Chat
            "com.google.android.gm", "com.microsoft.office.outlook", "ch.protonmail.android", "com.readdle.spark",
            "com.yahoo.mobile.client.android.mail", "net.thunderbird.android", "com.fsck.k9", "com.fastmail.app" ->
                return AiEditorContext.Email
            "com.google.android.keep", "notion.id", "md.obsidian", "com.samsung.android.app.notes",
            "com.microsoft.office.onenote", "com.standardnotes", "com.automattic.simplenote", "com.todoist",
            "com.ticktick.task", "com.google.android.apps.tasks" -> return AiEditorContext.Notes
            "com.openai.chatgpt", "com.anthropic.claude", "ai.perplexity.app.android", "com.google.android.apps.bard",
            "com.poe.android", "ai.x.grok", "com.deepseek.chat", "com.termux" -> return AiEditorContext.Prompt
        }
        return if (isMultiline &&
            (variation == InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE || action == EditorInfo.IME_ACTION_SEND)
        ) AiEditorContext.Chat else AiEditorContext.General
    }
}
