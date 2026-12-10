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
        store.recordText("ghp_1234567890abcdef123456")
        store.recordText("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTYifQ.sig")
        store.recordText("secret password", sensitive = true)

        assertTrue(store.recents().isEmpty())
        assertNull(store.activeOtp())

        // Regular text and 20-digit bank account numbers are NOT rejected
        store.recordText("0102-0123-45-1234567890")
        assertEquals(1, store.recents().size)
        assertEquals("0102-0123-45-1234567890", store.recents()[0].text)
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

        assertEquals(1, store.pinned().size)
        assertEquals(1, store.recents().size)

        // clearRecents only wipes RAM recents, preserving pinned entries
        store.clearRecents()
        assertTrue(store.recents().isEmpty())
        assertEquals(1, store.pinned().size)

        // New instance from same file restores pinned entries accurately
        val reloaded = ClipboardStore(file) { now + 120 * 60_000L }
        assertEquals(1, reloaded.pinned().size)
        assertEquals(multiline, reloaded.pinned()[0].text)
        assertTrue(reloaded.pinned()[0].pinned)
        assertEquals(1, reloaded.allEntries().size)

        // Unpin within TTL moves back to recents and updates file; delete removes completely
        val reloadedSameTime = ClipboardStore(file) { now }
        reloadedSameTime.unpin(pinTarget.id)
        assertTrue(reloadedSameTime.pinned().isEmpty())
        assertEquals(1, reloadedSameTime.recents().size)

        val reloadedAfterUnpin = ClipboardStore(file) { now }
        assertTrue(reloadedAfterUnpin.pinned().isEmpty())

        reloadedSameTime.delete(pinTarget.id)
        assertTrue(reloadedSameTime.allEntries().isEmpty())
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
}
