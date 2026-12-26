package com.sagisawa.accmobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class StringsParityTest {

    private data class StringEntry(
        val value: String,
        val translatable: Boolean
    )

    private val formatSpecRegex = Regex("""%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[a-zA-Z]""")

    private fun resolveResDir(): File {
        val candidates = listOf(File("src/main/res"), File("app/src/main/res"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/res from ${File(".").absolutePath}")
    }

    private fun parseStringsXml(file: File): Map<String, StringEntry> {
        assertTrue("Missing resource file: ${file.path}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = linkedMapOf<String, StringEntry>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            val name = el.getAttribute("name")
            assertTrue("Empty string name in ${file.path}", name.isNotEmpty())
            assertTrue("Duplicate key '$name' in ${file.path}", !map.containsKey(name))
            val translatable = el.getAttribute("translatable") != "false"
            val value = el.textContent.orEmpty()
            assertTrue("Empty value for '$name' in ${file.path}", value.isNotEmpty())
            map[name] = StringEntry(value, translatable)
        }
        return map
    }

    private fun parsePluralsXml(file: File): Map<String, Map<String, String>> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("plurals")
        val map = linkedMapOf<String, Map<String, String>>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            val name = el.getAttribute("name")
            assertTrue("Empty plurals name in ${file.path}", name.isNotEmpty())
            assertTrue("Duplicate plurals key '$name' in ${file.path}", !map.containsKey(name))
            val items = el.getElementsByTagName("item")
            val qtyMap = linkedMapOf<String, String>()
            for (j in 0 until items.length) {
                val item = items.item(j) as Element
                val qty = item.getAttribute("quantity")
                val value = item.textContent.orEmpty()
                assertTrue("Empty quantity in '$name' (${file.path})", qty.isNotEmpty())
                assertTrue("Empty plural value for '$name[$qty]' (${file.path})", value.isNotEmpty())
                qtyMap[qty] = value
            }
            assertTrue("Missing 'other' quantity for '$name' in ${file.path}", qtyMap.containsKey("other"))
            map[name] = qtyMap
        }
        return map
    }

    private fun extractPlaceholders(value: String): List<String> =
        formatSpecRegex.findAll(value).map { it.value }.sorted().toList()

    @Test
    fun allLocalesShareIdenticalKeysAndPlaceholders() {
        val resDir = resolveResDir()
        val defaultFile = resDir.resolve("values/strings.xml")
        val defaultStrings = parseStringsXml(defaultFile)
        val defaultPlurals = parsePluralsXml(defaultFile)
        val expectedKeys = defaultStrings.filterValues { it.translatable }.keys
        val expectedPluralKeys = defaultPlurals.keys

        val locales = listOf("values-en/strings.xml", "values-ja/strings.xml")
        for (relPath in locales) {
            val locFile = resDir.resolve(relPath)
            val localized = parseStringsXml(locFile)
            val missing = expectedKeys - localized.keys
            val extra = localized.keys - expectedKeys
            assertTrue("Missing keys in $relPath: $missing", missing.isEmpty())
            assertTrue("Extra or non-translatable keys in $relPath: $extra", extra.isEmpty())

            for (key in expectedKeys) {
                val basePh = extractPlaceholders(defaultStrings.getValue(key).value)
                val locPh = extractPlaceholders(localized.getValue(key).value)
                assertEquals(
                    "Placeholder mismatch for '$key' in $relPath",
                    basePh,
                    locPh
                )
            }

            val localizedPlurals = parsePluralsXml(locFile)
            val missingPlurals = expectedPluralKeys - localizedPlurals.keys
            val extraPlurals = localizedPlurals.keys - expectedPluralKeys
            assertTrue("Missing plurals in $relPath: $missingPlurals", missingPlurals.isEmpty())
            assertTrue("Extra plurals in $relPath: $extraPlurals", extraPlurals.isEmpty())
            for (key in expectedPluralKeys) {
                val basePh = extractPlaceholders(defaultPlurals.getValue(key).getValue("other"))
                for ((qty, value) in localizedPlurals.getValue(key)) {
                    assertEquals(
                        "Placeholder mismatch for plural '$key[$qty]' in $relPath",
                        basePh,
                        extractPlaceholders(value)
                    )
                }
            }
        }
    }
}
