package dev.nightjar.mast.enforcement.actions.nv_hardening

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NvFeatureMapDecoderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun file(features: String, profile: String = "lab-qualcomm-test", version: Int = 1) =
        """{"schemaVersion": $version, "profile": "$profile", "features": {$features}}"""

    @Test
    fun aValidMapGivesTheFilesOfEachFeature() {
        val map = NvFeatureMapDecoder.decode(
            file(""""disable_mdt": [{"path": "/nv/item_files/modem/test/mdt", "value": "01"}]"""),
            "lab-qualcomm-test",
        )
        assertThat(map?.items("disable_mdt")).containsExactly(NvFeatureItem("/nv/item_files/modem/test/mdt", "01"))
        assertThat(map?.items("lpp_gating")).isEmpty()
    }

    @Test
    fun notesAppliesAndSourceAreAcceptedAndDoNotChangeTheItems() {
        val text = """{"schemaVersion": 1, "profile": "lab-qualcomm-test", "notes": ["From a test."],
            "features": {"lpp_gating": [{"path": "/nv/item_files/a", "value": "00",
            "applies": "unknown", "source": "Synthetic."}]}}"""
        val map = NvFeatureMapDecoder.decode(text, "lab-qualcomm-test")
        assertThat(map?.items("lpp_gating")).containsExactly(NvFeatureItem("/nv/item_files/a", "00"))
    }

    private fun profileAsset(relative: String): java.io.File {
        var dir: java.io.File? = java.io.File("").absoluteFile
        var file: java.io.File? = null
        while (dir != null && file == null) {
            file = java.io.File(dir, "profiles/src/main/assets/$relative").takeIf { it.isFile }
            dir = dir.parentFile
        }
        return checkNotNull(file) { "profiles/src/main/assets/$relative is missing" }
    }

    @Test
    fun theReferencePhoneMapWritesEachSimCopyAndEveryFileIsAWritableAllowListEntry() {
        val map = checkNotNull(
            NvFeatureMapDecoder.decode(profileAsset("nvfeatures/oneplus13-cph2649.json").readText(), "oneplus13-cph2649"),
        )
        val cap = "/nv/item_files/modem/lte/rrc/cap"
        val sm = "/nv/item_files/gps/cgps/sm"

        assertThat(map.items(NvHardeningAction.DISABLE_MDT)).containsExactly(
            NvFeatureItem("$cap/mdt_r10_feature_disable", "01"),
            NvFeatureItem("$cap/mdt_r10_feature_disable_Subscription01", "01"),
        )
        assertThat(map.items(NvHardeningAction.LPP_GATING)).containsExactly(
            NvFeatureItem("$sm/gnss_lpp_enable", "00"),
            NvFeatureItem("$sm/gnss_lpp_enable_Subscription01", "00"),
        )
        // The stock mask 0x217 with only the bit that allows LPPe outside an emergency cleared.
        assertThat(map.items(NvHardeningAction.LEGACY_POSITIONING_KNOBS)).containsExactly(
            NvFeatureItem("$sm/gnss_lppe_cp_config", "07020000"),
            NvFeatureItem("$sm/gnss_lppe_cp_config_Subscription01", "07020000"),
            NvFeatureItem("$sm/gnss_lppe_up_config", "07020000"),
            NvFeatureItem("$sm/gnss_lppe_up_config_Subscription01", "07020000"),
        )

        val profile = Json.parseToJsonElement(
            profileAsset("devices/oneplus13-cph2649.json").readText(),
        ).let { it as JsonObject }
        val entries = (profile.getValue("nv_allowlist") as JsonArray)
            .map { it as JsonObject }
            .associateBy { (it.getValue("path") as JsonPrimitive).content }
        for (id in map.featureIds) {
            for (item in map.items(id)) {
                val entry = checkNotNull(entries[item.path]) { "${item.path} is not in the allow-list" }
                val writable = (entry["writable"] as? JsonPrimitive)?.content ?: "true"
                assertThat(writable).isEqualTo("true")
                val maxBytes = (entry.getValue("max_bytes") as JsonPrimitive).content.toInt()
                assertThat(item.onValue.length / 2).isAtMost(maxBytes)
            }
        }
        // The OEM capability word is listed read-only: no evidence gives the value to write.
        for (path in listOf("$cap/fdd_cap_r11", "$cap/fdd_cap_r11_Subscription01")) {
            assertThat((entries.getValue(path)["writable"] as JsonPrimitive).content)
                .isEqualTo("false")
        }
    }

    @Test
    fun theBundledGenericQualcommMapIsValid() {
        val map = NvFeatureMapDecoder.decode(profileAsset("nvfeatures/generic-qualcomm.json").readText(), "generic-qualcomm")
        assertThat(map?.featureIds).containsExactly(
            NvHardeningAction.QCOM_FAKE_BTS_BARRING,
            NvHardeningAction.DISABLE_MDT,
            NvHardeningAction.LPP_GATING,
            NvHardeningAction.LEGACY_POSITIONING_KNOBS,
            NvHardeningAction.REJECT_BACKOFF,
        )
    }

    @Test
    fun anyErrorRefusesTheWholeFile() {
        val good = """"disable_mdt": [{"path": "/nv/item_files/a", "value": "01"}]"""
        val cases = listOf(
            file(good, profile = "other-profile"),
            file(good, version = 2),
            file(""""disable_mdt": [{"path": "/nv/item_files/../a", "value": "01"}]"""),
            file(""""disable_mdt": [{"path": "nv/item_files/a", "value": "01"}]"""),
            file(""""disable_mdt": [{"path": "/nv/item_files/a", "value": "0A"}]"""),
            file(""""disable_mdt": [{"path": "/nv/item_files/a", "value": "1"}]"""),
            file(""""disable_mdt": [{"path": "/nv/item_files/a", "value": ""}]"""),
            file(""""disable_mdt": []"""),
            file(""""Disable": [{"path": "/nv/item_files/a", "value": "01"}]"""),
            file("$good, \"lpp_gating\": [{\"path\": \"/nv/item_files/a\", \"value\": \"00\"}]"),
            file(""""disable_mdt": [{"path": "/nv/item_files/a", "value": "01", "extra": 1}]"""),
            file(""""disable_mdt": [{"path": "/nv/item_files/a", "value": "01", "applies": "soon"}]"""),
            file(""""disable_mdt": [{"path": "/nv/item_files/a", "value": "01", "source": " "}]"""),
            "not json",
        )
        for (text in cases) {
            assertThat(NvFeatureMapDecoder.decode(text, "lab-qualcomm-test")).isNull()
        }
    }

    @Test
    fun theMemoryFileKeepsHeldValuesAndAbsentFiles() = runTest {
        val store = FileNvHardeningMemoryStore(folder.root, Dispatchers.Unconfined)
        assertThat(store.load("disable_mdt")).isEqualTo(NvHardeningState())

        val state = NvHardeningState().with(
            NvSnapshot("7", mapOf("/nv/item_files/a" to null, "/nv/item_files/b" to "00"), emptyMap()),
            mapOf("/nv/item_files/a" to null),
        )
        assertThat(store.save("disable_mdt", state)).isTrue()
        assertThat(store.load("disable_mdt")).isEqualTo(state)
        assertThat(store.save("../escape", state)).isFalse()
    }

    @Test
    fun onlyTheNewestSnapshotsAreKept() {
        var state = NvHardeningState()
        repeat(NvHardeningState.MAX_SNAPSHOTS + 5) { index ->
            state = state.with(NvSnapshot("$index", emptyMap(), emptyMap()), emptyMap())
        }
        assertThat(state.snapshots).hasSize(NvHardeningState.MAX_SNAPSHOTS)
        assertThat(state.snapshot("0")).isNull()
        assertThat(state.snapshot("${NvHardeningState.MAX_SNAPSHOTS + 4}")).isNotNull()
    }
}
