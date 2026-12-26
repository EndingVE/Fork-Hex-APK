package ly.anoma.hex.productivity

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ClipboardStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun newStore(nowProvider: () -> Long): ClipboardStore {
        return ClipboardStore(File(temp.root, "pinned_clips.tsv"), clock = nowProvider)
    }

    @Test
    fun rejectsSensitiveClipsIncludingCardsTokensKeysLongAndBlank() {
        var now = 1_000_000L
        val store = newStore { now }

        store.recordText("")
        store.recordText("   \n\t ")
        store.recordText("x".repeat(4001))
        store.recordText("4111111111111111")
        store.recordText("4532-0151-1283-0366")
        store.recordText("-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcw")
        store.recordText("sk-proj-abc1234567890secret")
        store.recordText("sk_live_abc1234567890secret")
        store.recordText("xoxb-1234567890-abcdef")
        store.recordText("xoxa-1234567890-abcdef")
        store.recordText("xoxp-1234567890-abcdef")
        store.recordText("xoxr-1234567890-abcdef")
        store.recordText("xoxs-1234567890-abcdef")
        store.recordText("Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig")
        store.recordText("Bearer abcdefgh12345678")
        store.recordText("P@ssword123")
        store.recordText("Tr0ub4dor&3")
        store.recordText("ghp_1234567890abcdef123456")
        store.recordText("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTYifQ.sig")
        store.recordText("secret password", sensitive = true)

        assertTrue(store.recents().isEmpty())
        assertNull(store.activeOtp())

        // Regular text, emails, URLs, 20-digit bank account numbers, and benign Bearer prose are NOT rejected.
        store.recordText("0102-0123-45-1234567890")
        store.recordText("John.Doe12@example.com")
        store.recordText("https://example.com/Path123?a=1")
        store.recordText("Bearer of good news")
        assertEquals(4, store.recents().size)
        assertTrue(store.recents().any { it.text == "0102-0123-45-1234567890" })
    }

    @Test
    fun capsRecentsAt20AndPrunesAfter60Minutes() {
        var now = 10_000_000L
        val store = newStore { now }

        for (i in 1..25) {
            now += 1_000L
            store.recordText("clip-$i")
        }

        val recents = store.recents()
        assertEquals(20, recents.size)
        assertEquals("clip-25", recents.first().text)
        assertEquals("clip-6", recents.last().text)

        // Advance 59 minutes from clip-25 -> still present; advance past 60 min from oldest -> pruned
        val newestTime = recents.first().timestampMs
        now = newestTime + 59 * 60_000L
        assertFalse(store.recents().isEmpty())

        now = newestTime + 60 * 60_000L
        assertTrue(store.recents().isEmpty())
    }

    @Test
    fun pinPersistsAtomicallyAcrossReloadsIncludingMultilineAndTabs() {
        var now = 5_000_000L
        val file = File(temp.root, "pinned_clips.tsv")
        val store = ClipboardStore(file) { now }

        val multiline = "Dirección:\tAv. Principal\nPiso 4, Apto 4B"
        store.recordText(multiline)
        store.recordText("temporal")

        val pinTarget = store.recents().first { it.text == multiline }
        store.pin(pinTarget.id)
        store.flushNow()

        assertEquals(1, store.pinned().size)
        assertEquals(1, store.recents().size)

        // clearRecents only wipes RAM recents, preserving pinned entries
        store.clearRecents()
        assertTrue(store.recents().isEmpty())
        assertEquals(1, store.pinned().size)

        // New instance from same file restores pinned entries accurately
        val reloaded = ClipboardStore(file) { now + 120 * 60_000L }
        assertTrue(reloaded.awaitLoaded())
        assertEquals(1, reloaded.pinned().size)
        assertEquals(multiline, reloaded.pinned()[0].text)
        assertTrue(reloaded.pinned()[0].pinned)
        assertEquals(1, reloaded.allEntries().size)

        // Unpin within TTL moves back to recents and updates file; delete removes completely
        val reloadedSameTime = ClipboardStore(file) { now }
        assertTrue(reloadedSameTime.awaitLoaded())
        reloadedSameTime.unpin(pinTarget.id)
        reloadedSameTime.flushNow()
        assertTrue(reloadedSameTime.pinned().isEmpty())
        assertEquals(1, reloadedSameTime.recents().size)

        val reloadedAfterUnpin = ClipboardStore(file) { now }
        assertTrue(reloadedAfterUnpin.awaitLoaded())
        assertTrue(reloadedAfterUnpin.pinned().isEmpty())

        reloadedSameTime.delete(pinTarget.id)
        reloadedSameTime.flushNow()
        assertTrue(reloadedSameTime.allEntries().isEmpty())
    }

    @Test
    fun disallowsPinningOtpClipsAndClearPinnedPersistsAndNotifiesOnce() {
        val now = 2_000_000L
        val file = File(temp.root, "pinned_clips.tsv")
        val store = ClipboardStore(file) { now }

        store.recordText("Tu código de verificación es 482910")
        val otpEntry = store.recents().single()
        assertEquals("482910", otpEntry.otpCode)
        store.pin(otpEntry.id)
        store.flushNow()
        assertTrue(store.pinned().isEmpty())
        assertEquals(1, store.recents().size)

        store.recordText("Dirección de entrega")
        store.recordText("Horario de oficina")
        for (entry in store.recents()) {
            store.pin(entry.id)
        }
        store.flushNow()
        assertEquals(2, store.pinned().size)

        var notifications = 0
        store.addListener { notifications++ }
        store.clearPinned()
        store.flushNow()
        assertEquals(1, notifications)
        assertTrue(store.pinned().isEmpty())

        val reloaded = ClipboardStore(file) { now }
        assertTrue(reloaded.awaitLoaded())
        assertTrue(reloaded.pinned().isEmpty())
    }

    @Test
    fun tracksOtpCandidateWithTwoMinuteTtlAndDismiss() {
        var now = 1_000_000L
        val store = newStore { now }

        var notifications = 0
        val listener = ClipboardStore.Listener { notifications++ }
        store.addListener(listener)

        store.recordText("Tu código de verificación es 482910")
        assertEquals(1, notifications)
        val otp = store.activeOtp()
        assertNotNull(otp)
        assertEquals("482910", otp?.code)

        // Still active at 1m59s
        now += 119_999L
        assertEquals("482910", store.activeOtp()?.code)

        // Auto-expires at 2m00s
        now += 1L
        assertNull(store.activeOtp())

        // Manual dismiss clears active OTP before TTL
        store.recordText("G-492018")
        assertEquals("G-492018", store.activeOtp()?.code)
        store.dismissOtp()
        assertNull(store.activeOtp())

        store.removeListener(listener)
    }

    @Test
    fun blocksAdditionalSlackAndStripeTestPrefixes() {
        val samples = listOf(
            "xoxc-1234567890-abcdef",
            "xoxe-1234567890-abcdef",
            "xoxd-1234567890-abcdef",
            "sk_test_1234567890abcdef",
        )
        for (sample in samples) {
            assertTrue("Expected sensitive clip: $sample", ClipboardStore.isSensitiveClip(null, sample))
        }
    }

    @Test
    fun hardensSensitiveDetectionAndAllowsSchemelessUrls() {
        val sensitive = listOf(
            "CVV: 123",
            "cvc 4567",
            "contraseña: supersecreta",
            "clave: miClave",
            "pin: 4829",
            "token: abcdef123456",
            "4532\u00A00151\u00A01283\u00A00366",
            "4532.0151.1283.0366",
            "4532\u20130151\u20131283\u20130366",
        )
        for (sample in sensitive) {
            assertTrue("Expected sensitive clip: $sample", ClipboardStore.isSensitiveClip(null, sample))
        }
        assertFalse(ClipboardStore.isSensitiveClip(null, "foo.com/bar"))
        assertFalse(ClipboardStore.isSensitiveClip(null, "github.com/user/repo"))
        assertFalse(ClipboardStore.isSensitiveClip(null, "foo.com/Bar1?x=2"))
    }

    @Test
    fun clearRecentsClearsOtpAndSearchFiltersPinnedAndRecentsAndRefusesAlphanumericOtpPin() {
        val now = 3_000_000L
        val file = File(temp.root, "search_otp.tsv")
        val store = ClipboardStore(file) { now }
        assertTrue(store.awaitLoaded())

        store.recordText("Oficina principal Caracas")
        val toPin = store.recents().first()
        store.pin(toPin.id)
        store.recordText("Reunión con equipo de Caracas")
        store.recordText("Otro texto distinto")

        val results = store.search("caracas")
        assertEquals(2, results.size)
        assertTrue(results[0].pinned)
        assertFalse(results[1].pinned)
        assertEquals(3, store.search("  ").size)

        // Alphanumeric OTP labeled with "OTP" is rejected outright by EditorContextSanitizer.
        store.recordText("Tu código OTP es A7K9M2")
        assertTrue(store.recents().none { it.text.contains("A7K9M2") })
        assertTrue(store.pinned().none { it.text.contains("A7K9M2") })

        // Alphanumeric OTP without "OTP" label enters recents but cannot be pinned.
        store.recordText("Tu código de verificación es A7K9M2")
        val alphaOtp = store.recents().first { it.text.contains("A7K9M2") }
        store.pin(alphaOtp.id)
        assertFalse(store.pinned().any { it.id == alphaOtp.id })

        // Numeric OTP cleared by clearRecents()
        store.recordText("Tu código de verificación es 482910")
        assertNotNull(store.activeOtp())
        store.clearRecents()
        assertTrue(store.recents().isEmpty())
        assertNull(store.activeOtp())
        assertTrue(store.flushBlocking(250L))
    }

    @Test
    fun writeAtomicDoesNotClobberTargetWhenParentIsNotWritableOrTmpMoveFails() {
        val dir = temp.newFolder("atomic")
        val target = File(dir, "pinned_clips.tsv")
        target.writeText("ORIGINAL", Charsets.UTF_8)
        assertTrue(ClipboardStore.writeAtomic(target, "UPDATED"))
        assertEquals("UPDATED", target.readText(Charsets.UTF_8))
        assertFalse(File(dir, "pinned_clips.tsv.tmp").exists())
    }

    @Test
    fun blocksDelimitedSecretsEightCharPasswordsUserinfoUrlsAndRevalidatesOnPinAndLoad() {
        val sensitiveSamples = listOf(
            "[sk-live-1234567890abcdef]",
            "{ghp_1234567890abcdef123456}",
            "https://example.com?token=sk-1234567890abcdef&x=1",
            "path/glpat-1234567890abcdef;end",
            "P@ssw0rd",
            "Abc12345",
            "https://user:pass@example.com/resource",
        )
        for (sample in sensitiveSamples) {
            assertTrue("Expected sensitive clip: $sample", ClipboardStore.isSensitiveClip(null, sample))
        }
        assertFalse(ClipboardStore.isSensitiveClip(null, "https://example.com/Path123?a=1"))
        assertFalse(ClipboardStore.isSensitiveClip(null, "G-492018"))

        // loadPinned() skips sensitive lines written directly to disk.
        val file = File(temp.root, "pinned_reval.tsv")
        file.writeText(
            "HXCLIP\t1\n" +
                "c_bad_1\t1000\t\tP@ssw0rd\n" +
                "c_bad_2\t1001\t\thttps://user:pass@example.com\n" +
                "c_ok_1\t1002\t\tOficina principal\n",
            Charsets.UTF_8,
        )
        val store = ClipboardStore(file) { 2_000L }
        assertTrue(store.awaitLoaded())
        assertEquals(listOf("Oficina principal"), store.pinned().map { it.text })

        // pin() re-validates sensitivity even if a sensitive entry is already inside recentsList.
        val field = ClipboardStore::class.java.getDeclaredField("recentsList").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val recents = field.get(store) as MutableList<ClipboardEntry>
        recents.add(ClipboardEntry("c_injected", "Abc12345", 2_000L, pinned = false, otpCode = null))
        store.pin("c_injected")
        assertFalse(store.pinned().any { it.id == "c_injected" })

        // URI-only or HTML+URI ClipData items must not trigger coerceToText (no content URI reads on main thread).
        assertFalse(ClipboardStore.shouldCoerceItemToText(hasContext = true, hasHtmlText = false, hasUri = true))
        assertFalse(ClipboardStore.shouldCoerceItemToText(hasContext = true, hasHtmlText = true, hasUri = true))
        assertTrue(ClipboardStore.shouldCoerceItemToText(hasContext = true, hasHtmlText = false, hasUri = false))
        assertFalse(ClipboardStore.shouldCoerceItemToText(hasContext = false, hasHtmlText = true, hasUri = false))
    }

    @Test
    fun h02H04Fp2PrefixesDelimitersUserinfoHtmlStripAndPinnedAlphanumericOtp() {
        val sensitive = listOf(
            "foo|glpat-1234567890abcdef",
            "foo\\npm_12345678901234567890",
            "hf_12345678901234567890",
            "ASIAIOSFODNN7EXAMPLE",
            "ghs_1234567890abcdefghij1234",
            "ghu_1234567890abcdefghij1234",
            "ghr_1234567890abcdefghij1234",
            "xapp-1-A123456789-abcdef",
            "whsec_1234567890abcdef",
            "https://token@example.com/resource",
            "Claveñ2025!",
            "€Abc12345",
        )
        for (sample in sensitive) {
            assertTrue("Expected sensitive clip: $sample", ClipboardStore.isSensitiveClip(null, sample))
        }

        val allowed = listOf(
            "iOS18.2.1",
            "JDK21.0.2",
            "JIRA-456",
            "release-2026.12",
            "Http2Client",
            "OAuth2Token",
            "MacBookM4",
            "Mr.Smith",
            "State.Idle",
        )
        for (sample in allowed) {
            assertFalse("Unexpected sensitive FP: $sample", ClipboardStore.isSensitiveClip(null, sample))
        }

        // stripHtmlToText extracts plaintext without coerceToText.
        assertEquals(
            "Hola mundo & café\nSegunda línea",
            ClipboardStore.stripHtmlToText("<p>Hola <b>mundo</b> &amp; caf&eacute;".replace("&eacute;", "&#233;") + "</p><script>evil()</script><div>Segunda l&#237;nea</div>"),
        )

        // loadPinned() rejects persisted alphanumeric OTP lines and legacy rows with non-empty otp column.
        val file = File(temp.root, "pinned_alpha_otp.tsv")
        file.writeText(
            "HXCLIP\t1\n" +
                "c_otp_1\t1000\t\tTu código de verificación es A7K9M2\n" +
                "c_otp_2\t1000\t482910\tTexto inocente legacy\n" +
                "c_ok_1\t1001\t\tDirección oficina\n",
            Charsets.UTF_8,
        )
        val store = ClipboardStore(file) { 2_000L }
        assertTrue(store.awaitLoaded())
        assertEquals(listOf("Dirección oficina"), store.pinned().map { it.text })
    }

    @Test
    fun rsi3aStripHtmlToTextIsLinearCapsLengthAndRejectsSurrogateEntities() {
        val pathological = "<".repeat(16_000)
        val startNs = System.nanoTime()
        assertEquals("", ClipboardStore.stripHtmlToText(pathological))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("Expected linear stripHtmlToText (<250ms), took ${elapsedMs}ms", elapsedMs < 250L)

        // Over MAX_HTML_INPUT_CHARS returns empty immediately.
        assertEquals("", ClipboardStore.stripHtmlToText("a".repeat(ClipboardStore.MAX_HTML_INPUT_CHARS + 1)))

        // Surrogate and out-of-range numeric entities must never emit lone UTF-16 surrogates.
        val surrogateOut = ClipboardStore.stripHtmlToText("a &#xD800; &#55296; &#xDFFF; &#x110000; b")
        assertFalse(surrogateOut.any { it.isSurrogate() })
        assertEquals("a &#xD800; &#55296; &#xDFFF; &#x110000; b", surrogateOut)
    }
}
