package dev.nightjar.mast.app.wiring.enforcement

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.policy3.EnforcementFeatureFilter
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.registry.capability.ProfileInput
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvFeatureMapDecoder
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningAction
import dev.nightjar.mast.portability.Profiles
import dev.nightjar.mast.portability.RepoFiles
import kotlinx.coroutines.test.runTest
import org.junit.Test

// Synthetic test data only: no real phone, identity or location.
class NvWriteWiringTest {

    @Test
    fun everyBundledFeatureMapIsValidAndNamesOnlyAllowListedFilesOfItsProfile() {
        val dir = RepoFiles.find("profiles/src/main/assets/${AssetNvFeatureMapSource.DIR}")
        val files = dir.listFiles { file -> file.name.endsWith(".json") }.orEmpty()
        assertThat(files).isNotEmpty()
        for (file in files) {
            val profileId = file.name.removeSuffix(".json")
            val map = NvFeatureMapDecoder.decode(file.readText(), profileId)
            assertThat(map).isNotNull()
            val profile = Profiles.bundled(profileId).profile
            val allowed = profile.nvAllowList.associateBy { it.path }
            // A generic profile has no allow-list: its map is reference data for device profiles.
            val generic = NvWriteWiringModule.detailsOf(profile).isGeneric
            for (featureId in map!!.featureIds) {
                assertThat(NvHardeningAction.FEATURES).contains(featureId)
                if (generic) continue
                for (item in map.items(featureId)) {
                    val entry = allowed[item.path]
                    assertThat(entry).isNotNull()
                    assertThat(item.onValue.length / 2).isAtMost(entry!!.maxBytes)
                }
            }
        }
    }

    @Test
    fun theReferencePhoneMakesOnlyTheMappedHardeningSettingsWritable() {
        val details = NvWriteWiringModule.detailsOf(Profiles.bundled("oneplus13-cph2649").profile)
        val writable = details.nvAllowList.filter { it.writable }
        assertThat(writable.map { it.path }).containsExactly(
            "/nv/item_files/modem/geran/grr/fake_bs_detection_enabled",
            "/nv/item_files/modem/geran/grr/fake_bts_cell_barring_enabled",
            "/nv/item_files/modem/lte/rrc/cap/mdt_r10_feature_disable",
            "/nv/item_files/gps/cgps/sm/gnss_lpp_enable",
            "/nv/item_files/gps/cgps/sm/gnss_lpp_enable_Subscription01",
            "/nv/item_files/modem/lte/rrc/cap/mdt_r10_feature_disable_Subscription01",
            "/nv/item_files/gps/cgps/sm/gnss_lppe_cp_config",
            "/nv/item_files/gps/cgps/sm/gnss_lppe_cp_config_Subscription01",
            "/nv/item_files/gps/cgps/sm/gnss_lppe_up_config",
            "/nv/item_files/gps/cgps/sm/gnss_lppe_up_config_Subscription01",
            "/nv/item_files/modem/nas/dos_mitigation_feature_config",
            "/nv/item_files/modem/nas/mm5g_dos_mitigation_feature_config",
        )
        // Every writable entry names a known timing.
        assertThat(writable.all { it.applies.name != "UNKNOWN" }).isTrue()
    }

    @Test
    fun theReferencePhoneCarriesItsUnsupportedCapabilitiesIntoTheDeviceView() {
        val details = NvWriteWiringModule.detailsOf(Profiles.bundled("oneplus13-cph2649").profile)

        assertThat(details.unsupportedCapabilities.map { it.id })
            .containsExactly("ctl.cipher.require", "ctl.transparency.enable")
        details.unsupportedCapabilities.forEach {
            assertThat(it.reason).isEqualTo("cap_reason_modem_unsupported")
        }
        assertThat(details.quirks).isEmpty()
    }

    @Test
    fun theReferencePhoneTogglesReadNotAvailableAndAStockPhoneListsNone() {
        val reference = ProfileInput.from(Profiles.bundled("oneplus13-cph2649").profile)
        for (id in listOf("ctl.cipher.require", "ctl.transparency.enable")) {
            val declared = reference.declared.getValue(CapabilityId(id))
            assertThat(declared.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertThat(declared.reasonKey).isEqualTo("cap_reason_modem_unsupported")
        }
        val generic = NvWriteWiringModule.detailsOf(Profiles.bundled("generic-qualcomm").profile)
        assertThat(generic.unsupportedCapabilities).isEmpty()
    }

    @Test
    fun aGenericProfileHasNoModemSettingAllowList() {
        val details = NvWriteWiringModule.detailsOf(Profiles.bundled("generic-qualcomm").profile)
        assertThat(details.isGeneric).isTrue()
        assertThat(details.nvAllowList).isEmpty()
    }

    @Test
    fun onlyCataloguedProtectiveFeaturesCountAsEnforcement() = runTest {
        val descriptors = object : FeatureDescriptorSource {
            override suspend fun descriptors() = error("no catalogue in this test")
        }
        // No catalogue: report every feature, so nothing is hidden.
        assertThat(EnforcementFeatureFilter(descriptors).isEnforcement("validated_detectors")).isTrue()
        assertThat(EnforcementFeatureFilter(null).isEnforcement("disable_mdt")).isTrue()
    }
}
