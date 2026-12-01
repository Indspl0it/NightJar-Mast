package dev.nightjar.mast.dal.registry.profile

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.NvAllowListEntry
import org.junit.Test

/** The profile maps to the device layer models without duplicates. */
class ProfileModelMappingTest {

    private fun profile(nvAllowList: String = ProfileFixtures.DEFAULT_NV): DeviceProfile {
        val json = ProfileFixtures.profileJson(nvAllowList = nvAllowList)
        val result = DeviceProfileParser.parse("devices/test-phone.json", json.toByteArray())
        check(result is ProfileParseResult.Parsed) { "Fixture must parse: $result" }
        return result.profile
    }

    private fun entry(path: String, applies: String = "live", writable: Boolean? = null, maxBytes: Int = 4): String {
        val writableMember = if (writable == null) "" else "\"writable\": $writable,"
        return """
            {"path": "$path", "encoding": "u32_le", "max_bytes": $maxBytes, $writableMember
             "applies": "$applies", "revert": "restore_prev"}
        """.trimIndent()
    }

    @Test
    fun allowListEntriesMapFieldByField() {
        val p = profile(
            nvAllowList = listOf(
                entry("/nv/a", applies = "live"),
                entry("/nv/b", applies = "on_modem_restart", writable = false),
                entry("/nv/c", applies = "unknown", maxBytes = 65536),
            ).joinToString(prefix = "[", postfix = "]"),
        )
        assertThat(p.toNvAllowList()).containsExactly(
            NvAllowListEntry("/nv/a", writable = true, maxBytes = 4, appliesLive = true),
            NvAllowListEntry("/nv/b", writable = false, maxBytes = 4, appliesLive = false),
            NvAllowListEntry("/nv/c", writable = true, maxBytes = 65536, appliesLive = false),
        ).inOrder()
    }

    @Test
    fun maskSetsAreFoundByTheirProfileNames() {
        val p = profile()
        assertThat(PROFILE_MASK_SETS.map { p.maskSet(it) })
            .containsExactly(p.maskSets.minimal, p.maskSets.standard, p.maskSets.research)
            .inOrder()
        assertThat(p.maskSet(MaskSet("other"))).isNull()
    }

    @Test
    fun theViewUsesTheProfileIdAndThePhoneValues() {
        val loaded = LoadedProfile("devices/test-phone.json", profile())
        val view = loaded.toView(DeviceIdentity("TestMaker", "TM-1", "fp"), device = "tm1", sdkInt = 36)
        assertThat(view).isEqualTo(DeviceProfileView("test-phone", "TestMaker", "TM-1", "tm1", 36))
    }
}
