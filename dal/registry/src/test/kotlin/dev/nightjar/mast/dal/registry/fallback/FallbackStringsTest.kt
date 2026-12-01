package dev.nightjar.mast.dal.registry.fallback

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Every reason key of the generic fallback has an English text. */
class FallbackStringsTest {

    @Test
    fun `every fallback reason key has a text`() {
        val texts = readStrings()

        for (key in listOf(FallbackReasons.NO_VERIFIED_NV_PATHS, FallbackReasons.NO_F3_MAP_FOR_BUILD)) {
            assertThat(texts[key]).isNotNull()
            assertThat(texts[key]!!.trim()).isNotEmpty()
            assertThat(texts[key]).doesNotContain("%")
        }
    }

    private fun readStrings(): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isExpandEntityReferences = false
        }
        val document = factory.newDocumentBuilder().parse(stringsFile())
        val nodes = document.getElementsByTagName("string")
        return (0 until nodes.length).associate { i ->
            val node = nodes.item(i)
            node.attributes.getNamedItem("name").nodeValue to node.textContent
        }
    }

    private fun stringsFile(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            listOf(
                File(dir, "src/main/res/values/strings_registry_profiles.xml"),
                File(dir, "dal/registry/src/main/res/values/strings_registry_profiles.xml"),
            ).firstOrNull { it.isFile }?.let { return it }
            dir = dir.parentFile
        }
        error("strings_registry_profiles.xml not found above ${File("").absolutePath}")
    }
}
