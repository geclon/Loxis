package com.gw7.netbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LocalizationParityTest {
    private val locales = listOf("values", "values-uk", "values-de", "values-es", "values-fr", "values-pl")
    private val placeholderRegex = Regex("""%(?:%|\d+\$[-#+ 0,(]*(?:\d+)?(?:\.\d+)?[a-zA-Z]|[-#+ 0,(]*(?:\d+)?(?:\.\d+)?[a-zA-Z])""")

    @Test
    fun allSixLocalesHaveIdenticalKeysNonEmptyValuesAndMatchingFormatSpecifiers() {
        val resRoot = resolveResRoot()
        val parsed = linkedMapOf<String, LinkedHashMap<String, String>>()

        for (dirName in locales) {
            val xmlFile = File(resRoot, "$dirName/strings.xml")
            assertTrue("Missing localization file: ${xmlFile.path}", xmlFile.isFile)
            val entries = parseStringsXml(xmlFile)
            assertTrue("Empty strings.xml: ${xmlFile.path}", entries.isNotEmpty())
            parsed[dirName] = entries
        }

        val base = parsed.getValue("values")
        val statusKeys = setOf("wear_link_ready", "wear_bluetooth_connected", "wear_sysproxy_closed",
            "wear_internet_checking", "wear_internet_unverified", "wear_hfp_turbo_paused")
        for ((locale, entries) in parsed) {
            assertTrue("Missing link or HFP status in $locale", entries.keys.containsAll(statusKeys))
            assertFalse(entries.getValue("wear_link_ready") == entries.getValue("wear_bluetooth_connected"))
            assertTrue(entries.getValue("wear_sysproxy_closed").contains("SysProxy"))
            assertTrue(entries.getValue("wear_hfp_turbo_paused").contains("HFP"))
            val missing = base.keys - entries.keys
            val extra = entries.keys - base.keys
            assertTrue("Missing keys in $locale/strings.xml: $missing", missing.isEmpty())
            assertTrue("Extra keys in $locale/strings.xml: $extra", extra.isEmpty())

            for ((key, value) in entries) {
                assertFalse("Blank value for $key in $locale/strings.xml", value.isBlank())
                if (locale != "values") {
                    assertEquals(
                        "Format specifiers mismatch for key '$key' in $locale/strings.xml",
                        extractPlaceholders(base.getValue(key)),
                        extractPlaceholders(value)
                    )
                }
            }
        }
    }

    private fun resolveResRoot(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res"),
            File("wear-app/app/src/main/res")
        )
        return candidates.firstOrNull { File(it, "values/strings.xml").isFile }
            ?: error("Could not locate wear-app/app/src/main/res from ${File(".").absolutePath}")
    }

    private fun parseStringsXml(file: File): LinkedHashMap<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        doc.documentElement.normalize()
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as? Element ?: continue
            val name = elem.getAttribute("name")
            assertFalse("Empty <string name> in ${file.path}", name.isBlank())
            assertFalse("Duplicate <string name=\"$name\"> in ${file.path}", map.containsKey(name))
            map[name] = elem.textContent ?: ""
        }
        return map
    }

    private fun extractPlaceholders(text: String): List<String> =
        placeholderRegex.findAll(text)
            .map { it.value }
            .filter { it != "%%" }
            .sorted()
            .toList()
}
