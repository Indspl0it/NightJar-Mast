package dev.nightjar.mast.dal.registry.probe.draft

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.chipset.ChipsetTestData
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.arr
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.num
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.obj
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.str
import org.junit.Test

class DraftProfileBuilderTest {

    @Test
    fun `the profile id joins manufacturer and model in lower case`() {
        assertThat(DraftProfileBuilder.profileId("TestMaker", "TM-1")).isEqualTo("testmaker-tm-1")
        assertThat(DraftProfileBuilder.profileId("Test Maker", "TM 1 (5G)")).isEqualTo("test-maker-tm-1-5g")
        assertThat(DraftProfileBuilder.profileId("--", "__")).isEqualTo(DraftProfileBuilder.UNKNOWN_ID)
        assertThat(DraftProfileBuilder.profileId(null, "TM-1")).isEqualTo(DraftProfileBuilder.UNKNOWN_ID)
        assertThat(DraftProfileBuilder.profileId("TestMaker", null)).isEqualTo(DraftProfileBuilder.UNKNOWN_ID)
        val long = DraftProfileBuilder.profileId("m".repeat(50), "x".repeat(50))
        assertThat(long.length).isAtMost(64)
        assertThat(long).matches("[a-z0-9][a-z0-9._-]{0,63}")
    }

    @Test
    fun `the fingerprint prefix is brand and product`() {
        assertThat(DraftProfileBuilder.fingerprintPrefix(DraftFixtures.FINGERPRINT)).isEqualTo("TestMaker/tm1_eea")
        assertThat(DraftProfileBuilder.fingerprintPrefix("nobrand")).isNull()
        assertThat(DraftProfileBuilder.fingerprintPrefix("/x/y")).isNull()
        assertThat(DraftProfileBuilder.fingerprintPrefix(null)).isNull()
    }

    @Test
    fun `the chipset token comes from the chipset maker`() {
        val chipsets = ChipsetTestData.bundled()
        assertThat(DraftProfileBuilder.chipsetOf("QTI", chipsets)).isEqualTo("qualcomm")
        assertThat(DraftProfileBuilder.chipsetOf("qualcomm", chipsets)).isEqualTo("qualcomm")
        assertThat(DraftProfileBuilder.chipsetOf("MediaTek", chipsets)).isEqualTo("mediatek")
        assertThat(DraftProfileBuilder.chipsetOf("Samsung", chipsets)).isEqualTo("shannon")
        assertThat(DraftProfileBuilder.chipsetOf("Other", chipsets)).isEqualTo("unknown")
        assertThat(DraftProfileBuilder.chipsetOf(null, chipsets)).isEqualTo("unknown")
    }

    @Test
    fun `an empty catalog gives the unknown chipset for every maker`() {
        assertThat(DraftProfileBuilder.chipsetOf("QTI", ChipsetCatalog.EMPTY)).isEqualTo("unknown")
    }

    @Test
    fun `the JSON writer escapes text and keeps key order`() {
        val text = DraftJson.write(
            obj("b" to str("a\"b\\c\n"), "a" to num(1), "list" to arr(listOf(str("x"))), "empty" to obj()),
        )

        val parsed = J.parse(text)
        assertThat(parsed.members.keys).containsExactly("b", "a", "list", "empty").inOrder()
        assertThat(parsed.members["b"]).isEqualTo(str("a\"b\\c\n"))
        assertThat(parsed.members["empty"]).isEqualTo(JsonObject(emptyMap()))
        assertThat(text).endsWith("\n")
    }
}
