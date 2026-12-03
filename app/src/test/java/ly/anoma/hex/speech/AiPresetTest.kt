package ly.anoma.hex.speech

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class AiPresetTest {
    private val multilineText = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE

    @Test fun singleLineSignalsWinBeforePackageMatching() {
        assertEquals(
            AiEditorContext.SingleLine,
            EditorContextClassifier.classify("com.whatsapp", multilineText, EditorInfo.IME_ACTION_SEARCH),
        )
        assertEquals(
            AiEditorContext.SingleLine,
            EditorContextClassifier.classify("com.whatsapp", multilineText, EditorInfo.IME_ACTION_GO),
        )
        assertEquals(
            AiEditorContext.SingleLine,
            EditorContextClassifier.classify(
                "com.google.android.gm",
                multilineText or InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT,
                0,
            ),
        )
        assertEquals(
            AiEditorContext.SingleLine,
            EditorContextClassifier.classify("com.slack", InputType.TYPE_CLASS_TEXT, 0),
        )
    }

    @Test fun addressAndNumericVariationsAreSingleLine() {
        for (variation in listOf(
            InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_FILTER,
            InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT,
        )) {
            assertEquals(
                "variation $variation",
                AiEditorContext.SingleLine,
                EditorContextClassifier.classify("com.whatsapp", multilineText or variation, 0),
            )
        }
        for (klass in listOf(InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME)) {
            assertEquals(
                "class $klass",
                AiEditorContext.SingleLine,
                EditorContextClassifier.classify("com.whatsapp", klass, 0),
            )
        }
    }

    @Test fun packageCatalogClassifiesMultilineEditors() {
        val expected = mapOf(
            AiEditorContext.Chat to listOf(
                "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "org.telegram.messenger.web",
                "org.thunderdog.challegram", "org.thoughtcrime.securesms", "com.slack", "com.discord",
                "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.facebook.orca",
                "com.instagram.android", "com.microsoft.teams",
            ),
            AiEditorContext.Email to listOf(
                "com.google.android.gm", "com.microsoft.office.outlook", "ch.protonmail.android", "com.readdle.spark",
                "com.yahoo.mobile.client.android.mail", "net.thunderbird.android", "com.fsck.k9", "com.fastmail.app",
            ),
            AiEditorContext.Notes to listOf(
                "com.google.android.keep", "notion.id", "md.obsidian", "com.samsung.android.app.notes",
                "com.microsoft.office.onenote", "com.standardnotes", "com.automattic.simplenote", "com.todoist",
                "com.ticktick.task", "com.google.android.apps.tasks",
            ),
            AiEditorContext.Prompt to listOf(
                "com.openai.chatgpt", "com.anthropic.claude", "ai.perplexity.app.android", "com.google.android.apps.bard",
                "com.poe.android", "ai.x.grok", "com.deepseek.chat", "com.termux",
            ),
        )
        for ((context, packages) in expected) {
            for (pkg in packages) {
                assertEquals(pkg, context, EditorContextClassifier.classify(pkg, multilineText, 0))
            }
        }
    }

    @Test fun normalizationTypeNullAndUnknownFallbacksFollowTheContract() {
        assertEquals(
            AiEditorContext.Chat,
            EditorContextClassifier.classify("com.Slack", multilineText, 0),
        )
        assertEquals(
            AiEditorContext.Prompt,
            EditorContextClassifier.classify("com.termux", 0, 0),
        )
        assertEquals(
            AiEditorContext.Chat,
            EditorContextClassifier.classify("com.unknown.app", multilineText, EditorInfo.IME_ACTION_SEND),
        )
        assertEquals(
            AiEditorContext.Chat,
            EditorContextClassifier.classify(
                "com.unknown.app",
                multilineText or InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
                0,
            ),
        )
        assertEquals(
            AiEditorContext.General,
            EditorContextClassifier.classify("com.unknown.app", multilineText, 0),
        )
        assertEquals(
            AiEditorContext.General,
            EditorContextClassifier.classify(null, 0, 0),
        )
    }

    @Test fun editorInfoOverloadUsesOnlyTheGenericClassifiedCategory() {
        assertEquals(AiEditorContext.General, EditorContextClassifier.classify(null as EditorInfo?))
        val info = EditorInfo().apply {
            packageName = "com.Slack"
            inputType = multilineText
            imeOptions = 0
        }
        assertEquals(AiEditorContext.Chat, EditorContextClassifier.classify(info))
    }
}
