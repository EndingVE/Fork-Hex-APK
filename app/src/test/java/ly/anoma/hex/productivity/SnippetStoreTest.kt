package ly.anoma.hex.productivity

import java.io.File
import ly.anoma.hex.typing.LearnedModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SnippetStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun persistsCustomSnippetsAndNormalizesTriggers() {
        val file = File(temp.root, "snippets.tsv")
        val store = SnippetStore(file)

        store.put(";Dirección", "Av. Libertador,\nEdif. Centro\tPiso 3", "Casa")
        store.put("Firma_Pro", "Saludos cordiales,\nStefano", "Firma")
        // Invalid triggers ignored
        store.put("a", "too short")
        store.put("bad@trigger", "invalid chars")
        store.put("empty", "   ")

        val list = store.list()
        assertEquals(2, list.size)
        assertEquals("direccion", list[0].trigger)
        assertEquals("firma_pro", list[1].trigger)

        val reloaded = SnippetStore(file)
        assertEquals(2, reloaded.list().size)
        assertEquals("Av. Libertador,\nEdif. Centro\tPiso 3", reloaded.list()[0].expansion)
        assertEquals("Casa", reloaded.list()[0].label)

        reloaded.remove(";firma_pro")
        assertEquals(1, reloaded.list().size)

        val reloadedAfterDelete = SnippetStore(file)
        assertEquals(1, reloadedAfterDelete.list().size)
        assertEquals("direccion", reloadedAfterDelete.list()[0].trigger)
    }

    @Test
    fun matchesExactAndUniquePrefixCustomSnippets() {
        val store = SnippetStore(File(temp.root, "snippets.tsv"))
        store.put("correo", "stefano@anoma.ly", "Correo personal")
        store.put("dir_casa", "Av. Principal 12", "Casa")
        store.put("dir_ofi", "Torre Empresarial 5", "Oficina")

        // Exact match at start or after whitespace
        val exact = store.match(";correo")
        assertEquals(";correo", exact?.rawTrigger)
        assertEquals("stefano@anoma.ly", exact?.expansion)
        assertEquals("Correo personal", exact?.label)

        val afterSpace = store.match("Escríbeme a ;CORREO")
        assertEquals(";CORREO", afterSpace?.rawTrigger)
        assertEquals("stefano@anoma.ly", afterSpace?.expansion)

        // Unique prefix (>= 3 chars)
        val prefix = store.match("Mi email es ;corr")
        assertEquals(";corr", prefix?.rawTrigger)
        assertEquals("stefano@anoma.ly", prefix?.expansion)

        // Prefix < 3 chars should not trigger prefix match
        assertNull(store.match(";co"))

        // Ambiguous prefix returns null
        assertNull(store.match(";dir"))
        // Disambiguated prefix matches uniquely
        assertEquals("Av. Principal 12", store.match(";dir_c")?.expansion)
    }

    @Test
    fun matchesQuickDataAndIgnoresMidWordSemicolons() {
        val store = SnippetStore(File(temp.root, "snippets.tsv"))
        store.put("correo", "custom@anoma.ly", "Custom")

        val quickData = listOf(
            LearnedModel.QuickData("Cédula", "V-12345678"),
            LearnedModel.QuickData("Correo", "quick@example.com"),
            LearnedModel.QuickData("Cuenta", "0102-0123-45-1234567890"),
            LearnedModel.QuickData("Teléfono", "+58 412 5551234"),
        )

        // Custom snippet wins over QuickData when both match
        assertEquals("custom@anoma.ly", store.match(";correo", quickData)?.expansion)

        // QuickData ASCII-folded matches (exact and >=3 char unique prefix)
        assertEquals("V-12345678", store.match("MI CI: ;cedula", quickData)?.expansion)
        assertEquals("V-12345678", store.match(";ced", quickData)?.expansion)
        assertEquals("0102-0123-45-1234567890", store.match(";cuenta", quickData)?.expansion)
        assertEquals("+58 412 5551234", store.match(";telefono", quickData)?.expansion)
        assertEquals("+58 412 5551234", store.match(";tel", quickData)?.expansion)

        // Opening punctuation boundaries trigger expansion
        assertEquals("custom@anoma.ly", store.match("(;correo", quickData)?.expansion)
        assertEquals("custom@anoma.ly", store.match("[;correo", quickData)?.expansion)
        assertEquals("custom@anoma.ly", store.match("{;correo", quickData)?.expansion)
        assertEquals("custom@anoma.ly", store.match("\";correo", quickData)?.expansion)
        assertEquals("custom@anoma.ly", store.match("';correo", quickData)?.expansion)
        assertEquals("custom@anoma.ly", store.match(",;correo", quickData)?.expansion)
        assertEquals("custom@anoma.ly", store.match(":;correo", quickData)?.expansion)

        // Mid-word semicolons, URLs, emails, and single-char tokens never trigger
        assertNull(store.match("foo;correo", quickData))
        assertNull(store.match("user@domain.com;cedula", quickData))
        assertNull(store.match("https://example.com/a;correo", quickData))
        assertNull(store.match(";c", quickData))
        assertTrue(store.list().size == 1)
    }

    @Test
    fun supportsSpanishBoundariesResolvePlaceholdersAndUpsertQuickSnippet() {
        val store = SnippetStore(File(temp.root, "snippets_ext.tsv"))
        assertTrue(store.upsertQuickSnippet(";saludo", "Hola {cursor}, hoy es {date} {time} [{clipboard}]", "Saludo"))
        assertFalse(store.upsertQuickSnippet("a", "invalid"))
        assertFalse(store.upsertQuickSnippet("ok", "   "))

        assertEquals("Saludo", store.match("¿;saludo")?.label)
        assertEquals("Saludo", store.match("¡;saludo")?.label)
        assertEquals("Saludo", store.match("—;saludo")?.label)

        val cal = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.DECEMBER, 25, 9, 5, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val resolved = SnippetStore.resolveExpansion(
            expansion = "Hola {cursor}, hoy es {date} {time} [{clipboard}]",
            nowMs = cal.timeInMillis,
            clipboardText = "valor {cursor}",
            secure = false,
        )
        assertEquals("Hola , hoy es 2026-12-25 09:05 [valor {cursor}]", resolved.text)
        assertEquals(5, resolved.cursorOffset)

        val secureResolved = SnippetStore.resolveExpansion(
            expansion = "Token: {clipboard}",
            nowMs = cal.timeInMillis,
            clipboardText = "secreto",
            secure = true,
        )
        assertEquals("Token: ", secureResolved.text)
        assertEquals(secureResolved.text.length, secureResolved.cursorOffset)

        val noCursor = SnippetStore.resolveExpansion("Simple texto")
        assertEquals("Simple texto", noCursor.text)
        assertEquals(12, noCursor.cursorOffset)
    }
}
