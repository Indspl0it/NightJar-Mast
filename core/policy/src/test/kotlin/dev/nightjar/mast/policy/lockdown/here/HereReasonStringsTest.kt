package dev.nightjar.mast.policy.lockdown.here

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Every "Here" reason has its text in English, and no text is left over. */
class HereReasonStringsTest {

    private fun names(path: String): Set<String> {
        val file = File(path)
        assertThat(file.isFile).isTrue()
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).map { nodes.item(it).attributes.getNamedItem("name").nodeValue }.toSet()
    }

    @Test
    fun eachReasonKeyIsAnEnglishString() {
        val keys = HereUnavailableReason.entries.map { it.reasonKey }.toSet()

        assertThat(keys).hasSize(HereUnavailableReason.entries.size)
        assertThat(names("src/main/res/values/strings_lockdown_here.xml")).isEqualTo(keys)
    }

    @Test
    fun eachReasonHasItsOwnTextResource() {
        assertThat(HereUnavailableReason.entries.map { it.textRes }.toSet()).hasSize(HereUnavailableReason.entries.size)
    }
}
