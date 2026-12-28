package me.gm.cleaner.client.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LocalizedResourcesTest {
    private val res = File("src/main/res")
    private val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()

    @Test fun behaviorEntryAvailableInEverySettingsVariant() {
        val variants = res.walkTopDown().filter { it.name == "service_more_options_preferences.xml" }.toList()
        check(variants.size >= 2)
        for (file in variants) {
            val nodes = parser.parse(file).getElementsByTagName("Preference")
            val entries = (0 until nodes.length).map { nodes.item(it) as Element }
                .filter { it.getAttribute("android:key") == "manage_behavior" }
            assertEquals(file.path, 1, entries.size)
            assertEquals("@string/behavior_manage", entries.single().getAttribute("android:title"))
        }
    }

    @Test fun externalRecordingUsesScopedSettingsOnlyWhereTheMasterSwitchExists() {
        for (file in res.walkTopDown().filter { it.name == "service_more_options_preferences.xml" }) {
            val nodes = parser.parse(file).getElementsByTagName("*")
            val entries = (0 until nodes.length).map { nodes.item(it) as Element }
            val master = "@string/record_external_app_specific_storage_key"
            val keys = entries.map { it.getAttribute("android:key") }
            check("@string/fuse_bpf_block_all_key" !in keys)
            for (key in listOf("external_recording_mode", "external_recording_apps")) {
                val scoped = entries.filter { it.getAttribute("android:key") == key }
                assertEquals(file.path, if (master in keys) 1 else 0, scoped.size)
                scoped.forEach {
                    assertEquals(master, it.getAttribute("android:dependency"))
                    assertEquals("false", it.getAttribute("android:persistent"))
                }
            }
        }
    }

    private fun strings(variant: String) = buildMap<String, Element> {
        for (file in res.resolve(variant).listFiles().orEmpty()) {
            if (file.extension != "xml" || file.name == "service_keys.xml") continue
            val nodes = parser.parse(file).documentElement.childNodes
            for (index in 0 until nodes.length) {
                val node = nodes.item(index) as? Element ?: continue
                if (node.tagName !in setOf("string", "plurals") || node.getAttribute("translatable") == "false") continue
                put(node.getAttribute("name"), node)
            }
        }
    }

    private fun arguments(text: String): List<String> {
        val format = Regex("""%(?:(\d+)[$])?[-+0 ,(]*\d*(?:\.\d+)?([sdfox])""")
        var implicit = 0
        return format.findAll(text).map {
            it.groupValues[1].ifEmpty { (++implicit).toString() } + it.groupValues[2]
        }.sorted().toList()
    }

    @Test fun localizedStringsKeepKeysAndFormatArguments() {
        val base = strings("values")
        check(base.isNotEmpty())
        for (variant in listOf("values-zh-rCN", "values-zh-rTW")) {
            val translated = strings(variant)
            assertEquals(variant, base.keys, translated.keys)
            for ((key, node) in translated) {
                val original = base.getValue(key)
                val label = "$variant/$key"
                assertEquals(label, original.tagName, node.tagName)
                if (node.tagName == "string") {
                    assertEquals(label, arguments(original.textContent), arguments(node.textContent))
                } else {
                    fun branches(element: Element) = element.getElementsByTagName("item").let { items ->
                        (0 until items.length).map { items.item(it) as Element }
                            .associate { it.getAttribute("quantity") to arguments(it.textContent) }
                    }
                    val reference = branches(original)
                    val localized = branches(node)
                    check("other" in localized) { label }
                    localized.forEach { (quantity, args) -> assertEquals(label, reference.getValue(quantity), args) }
                }
            }
        }
    }
}
