package dev.nightjar.mast.dal.registry.resolve

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

class ReasonStringsTest {

    /** The string names and texts in the reason strings file. */
    private fun strings(): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val document = factory.newDocumentBuilder().parse(ResolveFixtures.reasonStringsFile())
        val nodes = document.getElementsByTagName("string")
        return (0 until nodes.length).associate { i ->
            val element = nodes.item(i) as Element
            element.getAttribute("name") to element.textContent.trim()
        }
    }

    @Test
    fun everyReasonKeyHasAString() {
        val names = strings().keys

        assertThat(names).containsAtLeastElementsIn(CapabilityReasons.all)
        assertThat(names).containsAtLeastElementsIn(MergeReasons.all)
        assertThat(names).contains(ResolveReasons.INVALID_FEATURE)
        assertThat(names).containsExactlyElementsIn(ResolveReasons.all)
    }

    @Test
    fun everyStringHasText() {
        strings().forEach { (name, text) ->
            assertThat(text).isNotEmpty()
            assertThat(name).startsWith("cap_reason_")
        }
    }

    @Test
    fun theDefaultKeyOfEveryStatusHasAString() {
        val names = strings().keys
        for (status in AvailabilityStatus.entries) {
            for (level in listOf(null, InstallLevel.L1, InstallLevel.L2, InstallLevel.L3)) {
                assertThat(names).contains(MergeReasons.defaultFor(status, level))
            }
        }
    }

    @Test
    fun aKeyWithoutAStringFallsBackToTheStatusDefault() {
        assertThat(ResolveReasons.displayable("cap_reason_made_up", AvailabilityStatus.UNVERIFIED, null))
            .isEqualTo(CapabilityReasons.UNVERIFIED)
        assertThat(ResolveReasons.displayable(MergeReasons.PROBE_FAILED, AvailabilityStatus.UNAVAILABLE, null))
            .isEqualTo(MergeReasons.PROBE_FAILED)
    }
}
