package dev.nightjar.mast.enforcement.actions.nv_knob_explorer

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File

class KnobCatalogTest {
    @Test
    fun `valid entries are kept and bad or repeated entries are dropped`() {
        val catalog = requireNotNull(KnobCatalogDecoder.decode(NvKnobExplorerTest.resource("catalogue.json")))

        assertThat(catalog.knobs.keys).containsExactly(
            "/nv/item_files/modem/test/knob_a",
            "/nv/item_files/modem/test/knob_b",
        ).inOrder()
        assertThat(catalog.problems).hasSize(3)
        assertThat(catalog.problems.joinToString()).contains("path is not canonical")
        val a = catalog.knobs.getValue("/nv/item_files/modem/test/knob_a")
        assertThat(a.action).isEqualTo("test_action")
        assertThat(a.actionValue).isEqualTo("01")
        assertThat(a.seenInFirmware).containsExactly("TEST_BUILD_1")
        assertThat(catalog.knobs.getValue("/nv/item_files/modem/test/knob_b").action).isNull()
    }

    @Test
    fun `the shipped catalogue decodes without problems`() {
        val text = File("src/main/assets/${AssetKnobCatalogSource.ASSET}").readText()

        val catalog = requireNotNull(KnobCatalogDecoder.decode(text))

        assertThat(catalog.problems).isEmpty()
        assertThat(catalog.knobs).isNotEmpty()
    }

    @Test
    fun `a catalogue that is too large, too deep, of another version or not valid is refused`() {
        val pad = "x".repeat(KnobCatalogDecoder.MAX_TEXT_BYTES)
        val big = "{\"schemaVersion\": 1, \"knobs\": [], \"pad\": \"$pad\"}"
        val deep = "[".repeat(20) + "]".repeat(20)

        assertThat(KnobCatalogDecoder.decode(big)).isNull()
        assertThat(KnobCatalogDecoder.decode(deep)).isNull()
        assertThat(KnobCatalogDecoder.decode("{\"schemaVersion\": 2, \"knobs\": []}")).isNull()
        assertThat(KnobCatalogDecoder.decode("{\"knobs\": 5}")).isNull()
        assertThat(KnobCatalogDecoder.decode("not json")).isNull()
        assertThat(KnobCatalogDecoder.decode("{\"schemaVersion\": 1, \"knobs\": []}")?.knobs).isEmpty()
    }
}
