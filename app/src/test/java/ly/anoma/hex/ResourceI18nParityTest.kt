package ly.anoma.hex

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class ResourceI18nParityTest {

    private val placeholderRegex = Regex("""(?<!%)%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[a-zA-Z]""")

    private fun resolveResDir(): File {
        val candidates = listOf(File("src/main/res"), File("app/src/main/res"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate Android res dir from ${File(".").absolutePath}")
    }

    private fun parseStrings(dir: File, localeLabel: String): Map<String, String> {
        val files = dir.listFiles { file ->
            file.isFile && file.name.startsWith("strings") && file.name.endsWith(".xml")
        }?.sortedBy { it.name }.orEmpty()
        assertTrue("Expected strings*.xml files in ${dir.path}", files.isNotEmpty())

        val factory = DocumentBuilderFactory.newInstance()
        val allSeen = HashSet<String>()
        val result = LinkedHashMap<String, String>()
        val duplicates = ArrayList<String>()

        for (file in files) {
            val doc = factory.newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val name = el.getAttribute("name")
                if (name.isBlank()) continue
                if (!allSeen.add(name)) {
                    duplicates.add("$localeLabel:${file.name}:$name")
                    continue
                }
                if (el.getAttribute("translatable").equals("false", ignoreCase = true)) continue
                result[name] = el.textContent.orEmpty()
            }
        }
        assertTrue("Duplicate <string> keys found: $duplicates", duplicates.isEmpty())
        return result
    }

    private fun extractPlaceholders(value: String): Map<String, Int> {
        val sanitized = value.replace("%%", "")
        val counts = LinkedHashMap<String, Int>()
        for (match in placeholderRegex.findAll(sanitized)) {
            val token = match.value
            counts[token] = (counts[token] ?: 0) + 1
        }
        return counts
    }

    @Test
    fun englishAndSpanishResourcesHaveExactKeyAndPlaceholderParity() {
        val resDir = resolveResDir()
        val en = parseStrings(File(resDir, "values"), "values")
        val es = parseStrings(File(resDir, "values-es"), "values-es")

        val missingInEs = en.keys - es.keys
        val extraInEs = es.keys - en.keys
        assertTrue("Keys missing in values-es: $missingInEs", missingInEs.isEmpty())
        assertTrue("Extra keys in values-es not in values: $extraInEs", extraInEs.isEmpty())

        val placeholderMismatches = ArrayList<String>()
        for ((key, enVal) in en) {
            val esVal = es.getValue(key)
            val enPh = extractPlaceholders(enVal)
            val esPh = extractPlaceholders(esVal)
            if (enPh != esPh) {
                placeholderMismatches.add("$key: en=$enPh es=$esPh")
            }
        }
        assertEquals("Placeholder mismatches between values and values-es", emptyList<String>(), placeholderMismatches)
    }

    private fun parsePlurals(dir: File, localeLabel: String): Map<String, Map<String, String>> {
        val files = dir.listFiles { file ->
            file.isFile && file.name.startsWith("strings") && file.name.endsWith(".xml")
        }?.sortedBy { it.name }.orEmpty()
        assertTrue("Expected strings*.xml files in ${dir.path}", files.isNotEmpty())

        val factory = DocumentBuilderFactory.newInstance()
        val allSeen = HashSet<String>()
        val result = LinkedHashMap<String, Map<String, String>>()
        val duplicates = ArrayList<String>()
        val duplicateQuantities = ArrayList<String>()

        for (file in files) {
            val doc = factory.newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("plurals")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val name = el.getAttribute("name")
                if (name.isBlank()) continue
                if (!allSeen.add(name)) {
                    duplicates.add("$localeLabel:${file.name}:$name")
                    continue
                }
                if (el.getAttribute("translatable").equals("false", ignoreCase = true)) continue
                val items = el.getElementsByTagName("item")
                val quantities = LinkedHashMap<String, String>()
                for (j in 0 until items.length) {
                    val item = items.item(j) as? Element ?: continue
                    val qty = item.getAttribute("quantity")
                    if (qty.isBlank()) continue
                    if (quantities.containsKey(qty)) {
                        duplicateQuantities.add("$localeLabel:${file.name}:$name:$qty")
                        continue
                    }
                    quantities[qty] = item.textContent.orEmpty()
                }
                result[name] = quantities
            }
        }
        assertTrue("Duplicate <plurals> keys found: $duplicates", duplicates.isEmpty())
        assertTrue("Duplicate <plurals> quantities found: $duplicateQuantities", duplicateQuantities.isEmpty())
        return result
    }

    @Test
    fun englishAndSpanishPluralsHaveExactKeyQuantityAndPlaceholderParity() {
        val resDir = resolveResDir()
        val en = parsePlurals(File(resDir, "values"), "values")
        val es = parsePlurals(File(resDir, "values-es"), "values-es")

        val missingInEs = en.keys - es.keys
        val extraInEs = es.keys - en.keys
        assertTrue("Plurals missing in values-es: $missingInEs", missingInEs.isEmpty())
        assertTrue("Extra plurals in values-es not in values: $extraInEs", extraInEs.isEmpty())

        val quantityMismatches = ArrayList<String>()
        val placeholderMismatches = ArrayList<String>()
        val expectedEnQuantities = setOf("one", "other")
        val expectedEsQuantities = setOf("one", "many", "other")
        for ((key, enQuantities) in en) {
            val esQuantities = es.getValue(key)
            if (enQuantities.keys != expectedEnQuantities || esQuantities.keys != expectedEsQuantities) {
                quantityMismatches.add("$key: en=${enQuantities.keys} es=${esQuantities.keys}")
                continue
            }
            for ((qty, enVal) in enQuantities) {
                val esVal = esQuantities.getValue(qty)
                val enPh = extractPlaceholders(enVal)
                val esPh = extractPlaceholders(esVal)
                if (enPh != esPh) {
                    placeholderMismatches.add("$key[$qty]: en=$enPh es=$esPh")
                }
            }
            val enOtherPh = extractPlaceholders(enQuantities.getValue("other"))
            val esManyPh = extractPlaceholders(esQuantities.getValue("many"))
            if (enOtherPh != esManyPh) {
                placeholderMismatches.add("$key[many]: en[other]=$enOtherPh es[many]=$esManyPh")
            }
        }
        assertEquals("Plural quantity mismatches between values and values-es", emptyList<String>(), quantityMismatches)
        assertEquals("Plural placeholder mismatches between values and values-es", emptyList<String>(), placeholderMismatches)
    }
}
