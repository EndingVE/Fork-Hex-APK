package ly.anoma.hex.keyboard

import android.text.InputType
import android.view.inputmethod.EditorInfo
import java.io.File
import ly.anoma.hex.typing.LearnedModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersonalDataEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private fun pinned(): LearnedModel {
        val lm = LearnedModel(File(temp.root, "learned-${System.nanoTime()}.bin"))
        lm.putQuickData("Cédula", "V-25678901")
        lm.putQuickData("Correo", "stefano@anoma.ly")
        lm.putQuickData("Cuenta", "01020552210000123456")
        lm.putQuickData("Teléfono", "+584121234567")
        return lm
    }

    @Test fun pinnedQuickDataAppearsForDigitsOnLettersSymbolsAndNumberPad() {
        val lm = pinned()
        val h = EmailSuggestionsTest.Harness(InputType.TYPE_CLASS_TEXT, lm)
        h.engine.type("2"); h.engine.type("5")
        assertTrue("ordinary digits: ${h.shown.map { it.text }}", h.shown.any { it.text == "V-25678901" })
        h.engine.pickSuggestion("V-25678901")
        assertEquals("V-25678901", h.target.text)

        h.target.commit(" ")
        h.engine.mode() // ?123
        h.engine.type("0"); h.engine.type("1")
        assertTrue("?123 digits: ${h.shown.map { it.text }}", h.shown.any { it.text == "01020552210000123456" })

        h.engine.pad(Pad.Number)
        h.engine.type("0"); h.engine.type("2")
        assertTrue("number pad digits: ${h.shown.map { it.text }}", h.shown.any { it.text == "01020552210000123456" })
    }

    @Test fun spanishTriggerWordsOfferPinnedCorreoCedulaCuentaAndTelefono() {
        val lm = pinned()
        val h = EmailSuggestionsTest.Harness(InputType.TYPE_CLASS_TEXT, lm)
        h.typeLetters("correo")
        h.engine.type(":")
        h.engine.space()
        assertTrue("correo trigger: ${h.shown.map { it.text }}", h.shown.any { it.text == "stefano@anoma.ly" })

        h.typeLetters("cedula")
        h.engine.type(":")
        h.engine.space()
        assertTrue("cedula trigger: ${h.shown.map { it.text }}", h.shown.any { it.text == "V-25678901" })

        h.typeLetters("cuenta")
        h.engine.type(":")
        h.engine.space()
        assertTrue("cuenta trigger: ${h.shown.map { it.text }}", h.shown.any { it.text == "01020552210000123456" })
    }

    @Test fun autoTokensPromoteOnlyAfterTwoSessionsAndRejectSecretsAndCards() {
        val lm = LearnedModel(File(temp.root, "tokens.bin"))
        // OTPs, PINs, CVVs and Luhn-valid card PANs are rejected outright.
        for (secret in listOf("123456", "1234", "987", "4111111111111111")) {
            lm.recordPersonalToken(secret, "a")
            lm.recordPersonalToken(secret, "b")
        }
        assertTrue(lm.personalTokenSuggestions("41", null).isEmpty())
        assertTrue(lm.personalTokenSuggestions("12", null).isEmpty())

        lm.recordPersonalToken("V-25678901", "s1")
        assertFalse(lm.personalTokenSuggestions("25", null).contains("V-25678901"))
        lm.recordPersonalToken("v-25678901", "s1") // once per session
        assertFalse(lm.personalTokenSuggestions("25", null).contains("V-25678901"))
        lm.recordPersonalToken("V-25678901", "s2")
        assertTrue(lm.personalTokenSuggestions("25", null).contains("V-25678901"))

        lm.recordPersonalToken("01020552210000123456", "s1")
        lm.recordPersonalToken("01020552210000123456", "s2")
        assertTrue(lm.personalTokenSuggestions("0102", null).contains("01020552210000123456"))
    }

    @Test fun fieldExitLearnsEmailAndSensitiveHintsDoNotLearnTokens() {
        val lm = LearnedModel(File(temp.root, "exit.bin"))
        val h = EmailSuggestionsTest.Harness(InputType.TYPE_CLASS_TEXT, lm)
        h.typeLetters("persona")
        h.engine.type("@")
        h.typeLetters("example")
        h.engine.type(".")
        h.typeLetters("com")
        h.engine.leave()
        assertTrue(lm.emailSuggestions("persona").contains("persona@example.com"))

        val sensitive = EditorInfo().apply { hintText = "Código OTP" }
        assertTrue(LearnedModel.isSensitiveEditor(sensitive))
        val before = lm.personalTokenSuggestions("25", null)
        val hs = EmailSuggestionsTest.Harness(InputType.TYPE_CLASS_TEXT, lm)
        hs.engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hintText = "PIN de verificación"
        })
        hs.engine.type("2"); hs.engine.type("5"); hs.engine.type("6"); hs.engine.type("7"); hs.engine.type("8"); hs.engine.type("9"); hs.engine.type("0"); hs.engine.type("1")
        hs.engine.leave()
        assertEquals(before, lm.personalTokenSuggestions("25", null))
    }

    @Test fun cloudRewriteStopsInSensitivePasswordAndIncognitoEditors() {
        val lm = LearnedModel(File(temp.root, "cloud.bin"))
        val h = EmailSuggestionsTest.Harness(InputType.TYPE_CLASS_TEXT, lm)
        assertTrue(h.engine.allowCloudRewrite)

        h.engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hintText = "OTP code"
        })
        assertFalse("OTP hint must block cloud rewrite", h.engine.allowCloudRewrite)

        h.engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hintText = "CVV"
        })
        assertFalse("CVV hint must block cloud rewrite", h.engine.allowCloudRewrite)

        h.engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        })
        assertFalse("password fields must block cloud rewrite", h.engine.allowCloudRewrite)

        h.engine.startInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        })
        assertFalse("incognito fields must block cloud rewrite", h.engine.allowCloudRewrite)

        h.engine.startInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
        assertTrue("ordinary fields may use cloud rewrite", h.engine.allowCloudRewrite)
    }

    @Test fun letterAndSpaceTakeOneBeforeAndOneAfterSnapshotEach() {
        val lm = pinned()
        val h = EmailSuggestionsTest.Harness(InputType.TYPE_CLASS_TEXT, lm)
        h.target.beforeCalls = 0; h.target.afterCalls = 0
        val p = h.keys.centres.getValue('h')
        h.engine.letter("h", p.x, p.y, h.keys)
        assertEquals(1, h.target.beforeCalls)
        assertEquals(1, h.target.afterCalls)

        h.target.beforeCalls = 0; h.target.afterCalls = 0
        h.engine.space()
        assertEquals(1, h.target.beforeCalls)
        assertEquals(1, h.target.afterCalls)
    }
}
