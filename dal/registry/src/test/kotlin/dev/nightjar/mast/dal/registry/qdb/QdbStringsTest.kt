package dev.nightjar.mast.dal.registry.qdb

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** The Health text for a qdb mismatch exists and names the build ID once. */
class QdbStringsTest {

    @Test
    fun `the health key has an English text with the build ID argument`() {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isExpandEntityReferences = false
        }
        val document = factory.newDocumentBuilder().parse(stringsFile())
        val nodes = document.getElementsByTagName("string")
        val texts = (0 until nodes.length).associate { i ->
            val node = nodes.item(i)
            node.attributes.getNamedItem("name").nodeValue to node.textContent
        }

        val text = texts[QdbMatcher.HEALTH_STRING_KEY]
        assertThat(text).isNotNull()
        assertThat(text!!.windowed(BUILD_ARG.length).count { it == BUILD_ARG }).isEqualTo(1)
        assertThat(text).doesNotContain(";")
    }

    private fun stringsFile(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            listOf(
                File(dir, "src/main/res/values/strings_registry_qdb.xml"),
                File(dir, "dal/registry/src/main/res/values/strings_registry_qdb.xml"),
            ).firstOrNull { it.isFile }?.let { return it }
            dir = dir.parentFile
        }
        error("strings_registry_qdb.xml not found above ${File("").absolutePath}")
    }

    private companion object {
        /** The build ID argument of the Health text. */
        const val BUILD_ARG = "%1\$s"
    }
}
