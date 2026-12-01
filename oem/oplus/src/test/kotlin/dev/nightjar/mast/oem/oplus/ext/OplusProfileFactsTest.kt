package dev.nightjar.mast.oem.oplus.ext

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.oem.oplus.keylog.KeyLogTypes
import org.junit.Test

class OplusProfileFactsTest {
    private class Items(
        private val ids: Map<String, Map<String, Long>> = emptyMap(),
        private val texts: Map<String, List<String>> = emptyMap(),
    ) : OplusProfileItems {
        override fun ids(name: String): Map<String, Long>? = ids[name]

        override fun texts(name: String): List<String>? = texts[name]
    }

    private val items = Items(
        ids = mapOf(
            OplusProfileFacts.KEYLOG_TYPES_ITEM to mapOf("fake_bs_blocked" to 70L, "frequent_paging" to 141L),
            OplusProfileFacts.SUBSYS_SCENES_ITEM to mapOf("ignore_23g_redirect" to 102L),
        ),
        texts = mapOf(OplusProfileFacts.SUBSYS_METHODS_ITEM to listOf("sendSceneMode", "getSceneMode")),
    )

    @Test
    fun `an OPLUS profile gives its key-log types, subsys methods and scenes`() {
        val facts = OplusProfileFacts.from(OplusExtension.VENDOR, items)

        assertThat(facts.isOplus).isTrue()
        assertThat(facts.keyLogTypes).isEqualTo(KeyLogTypes(70, 141))
        assertThat(facts.subsysMethods).containsExactly("sendSceneMode", "getSceneMode")
        assertThat(facts.sceneIds).containsExactly("ignore_23g_redirect", 102L)
    }

    @Test
    fun `a profile of another extension or none gives no OPLUS item`() {
        for (extension in listOf("other", null)) {
            val facts = OplusProfileFacts.from(extension, items)

            assertThat(facts.isOplus).isFalse()
            assertThat(facts.keyLogTypes).isEqualTo(KeyLogTypes.NONE)
            assertThat(facts.subsysMethods).isEmpty()
            assertThat(facts.sceneIds).isEmpty()
        }
    }

    @Test
    fun `a missing group or an item of the wrong kind counts as absent`() {
        assertThat(OplusProfileFacts.from(OplusExtension.VENDOR, null).keyLogTypes).isEqualTo(KeyLogTypes.NONE)
        assertThat(OplusProfileFacts.from(OplusExtension.VENDOR, Items()).subsysMethods).isEmpty()
        // The key-log item holds texts here, not numbers: the item reader gives null for it.
        val wrongKind = Items(texts = mapOf(OplusProfileFacts.KEYLOG_TYPES_ITEM to listOf("70")))
        assertThat(OplusProfileFacts.from(OplusExtension.VENDOR, wrongKind).keyLogTypes).isEqualTo(KeyLogTypes.NONE)
    }
}
