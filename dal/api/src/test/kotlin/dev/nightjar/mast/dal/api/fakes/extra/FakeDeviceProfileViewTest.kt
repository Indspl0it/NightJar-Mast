package dev.nightjar.mast.dal.api.fakes.extra

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.profile.NvAllowEntry
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.dal.api.profile.UnsupportedCapability
import org.junit.Test

class FakeDeviceProfileViewTest {

    @Test
    fun theReferenceProfileHasAWritableAndAReadOnlyEntry() {
        val p = FakeDeviceProfileView.reference()

        assertThat(p.profileId).isEqualTo(ProfileIds.ONEPLUS13_CPH2649)
        assertThat(p.isGeneric).isFalse()
        assertThat(p.oemExtension).isEqualTo(FakeDeviceProfileView.REFERENCE_OEM_EXTENSION)
        assertThat(p.nvEntry(FakeDeviceProfileView.REFERENCE_NV_PATH)?.writable).isTrue()
        assertThat(p.nvEntry(FakeDeviceProfileView.REFERENCE_READ_ONLY_NV_PATH)?.writable).isFalse()
        assertThat(p.backupPartitions).isNotEmpty()
    }

    @Test
    fun theReferenceProfileTakesOverrides() {
        val p = FakeDeviceProfileView.reference(
            nvAllowList = emptyList(),
            quirks = emptySet(),
            maskSets = setOf("base"),
        )

        assertThat(p.nvAllowList).isEmpty()
        assertThat(p.quirks).isEmpty()
        assertThat(p.maskSets).containsExactly("base")
    }

    @Test
    fun unsupportedCapabilitiesAreEmptyByDefaultAndKeepOneEntryPerId() {
        assertThat(FakeDeviceProfileView.reference().unsupportedCapabilities).isEmpty()
        assertThat(FakeDeviceProfileView.reference().unsupportedCapability("ctl.cipher.require")).isNull()

        val first = UnsupportedCapability("ctl.cipher.require", "cap_reason_modem_unsupported")
        val repeated = UnsupportedCapability("ctl.cipher.require", "cap_reason_oem_absent")
        val other = UnsupportedCapability("ctl.transparency.enable", "cap_reason_modem_unsupported")
        val p = FakeDeviceProfileView.reference(unsupportedCapabilities = listOf(first, repeated, other))

        assertThat(p.unsupportedCapabilities).containsExactly(first, other).inOrder()
        assertThat(p.unsupportedCapability("ctl.cipher.require")).isEqualTo(first)
        assertThat(p.unsupportedCapability("ctl.n1.mode")).isNull()
    }

    @Test
    fun unsupportedCapabilitiesTakePartInEqualityAndAreACopy() {
        val entry = UnsupportedCapability("ctl.cipher.require", "cap_reason_modem_unsupported")
        val source = mutableListOf(entry)
        val p = FakeDeviceProfileView.reference(unsupportedCapabilities = source)
        source.clear()

        assertThat(p.unsupportedCapabilities).containsExactly(entry)
        assertThat(p).isNotEqualTo(FakeDeviceProfileView.reference())
        assertThat(p).isEqualTo(FakeDeviceProfileView.reference(unsupportedCapabilities = listOf(entry)))
        assertThat(p.hashCode())
            .isEqualTo(FakeDeviceProfileView.reference(unsupportedCapabilities = listOf(entry)).hashCode())
    }

    @Test(expected = IllegalArgumentException::class)
    fun anUnsupportedCapabilityNeedsAnId() {
        UnsupportedCapability(" ", "cap_reason_modem_unsupported")
    }

    @Test(expected = IllegalArgumentException::class)
    fun anUnsupportedCapabilityNeedsAReason() {
        UnsupportedCapability("ctl.cipher.require", "")
    }

    @Test
    fun genericProfilesAllowNoNvWritesWhateverTheyAreGiven() {
        val entry = FakeDeviceProfileView.reference().nvAllowList.first()
        val given: List<NvAllowEntry> = listOf(entry)

        for (p in listOf(FakeDeviceProfileView.genericQualcomm(given), FakeDeviceProfileView.genericAosp(given))) {
            assertThat(p.isGeneric).isTrue()
            assertThat(p.nvAllowList).isEmpty()
            assertThat(p.oemExtension).isNull()
        }
        assertThat(FakeDeviceProfileView.genericAosp().backupPartitions).isEmpty()
    }

    @Test
    fun equalBuildersGiveEqualProfiles() {
        assertThat(FakeDeviceProfileView.reference()).isEqualTo(FakeDeviceProfileView.reference())
        assertThat(FakeDeviceProfileView.reference().hashCode()).isEqualTo(FakeDeviceProfileView.reference().hashCode())
        assertThat(FakeDeviceProfileView.genericQualcomm()).isNotEqualTo(FakeDeviceProfileView.genericAosp())
    }
}
