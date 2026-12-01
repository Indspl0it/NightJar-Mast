package dev.nightjar.mast.dal.api.fakes.extra

import dev.nightjar.mast.dal.api.profile.BackendIds
import dev.nightjar.mast.dal.api.profile.DeviceProfileDetails
import dev.nightjar.mast.dal.api.profile.GpsConfPath
import dev.nightjar.mast.dal.api.profile.NvAllowEntry
import dev.nightjar.mast.dal.api.profile.NvApplies
import dev.nightjar.mast.dal.api.profile.NvRevert
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.dal.api.profile.UnsupportedCapability

/**
 * Builders of [DeviceProfileDetails] for tests.
 *
 * The values are synthetic. The reference profile has the shape of the reference phone profile
 * (a Qualcomm backend with the OEM extension, an NV allow-list and backup partitions),
 * but its paths and notes are test values, not a copy of the shipped profile.
 */
public object FakeDeviceProfileView {

    /** The OEM extension ID of the reference profile. */
    public const val REFERENCE_OEM_EXTENSION: String = "oplus"

    /** The NV path that the reference profile allows to write. */
    public const val REFERENCE_NV_PATH: String = "/nv/item_files/modem/test/allowed_item"

    /** The NV path that the reference profile lists as read-only. */
    public const val REFERENCE_READ_ONLY_NV_PATH: String = "/nv/item_files/modem/test/read_only_item"

    /** A test profile for the reference phone. Pass values to change single parts. */
    public fun reference(
        nvAllowList: List<NvAllowEntry> = listOf(
            NvAllowEntry(
                path = REFERENCE_NV_PATH,
                encoding = "u8",
                maxBytes = 1,
                writable = true,
                applies = NvApplies.ON_MODEM_RESTART,
                revert = NvRevert.RESTORE_PREV,
            ),
            NvAllowEntry(
                path = REFERENCE_READ_ONLY_NV_PATH,
                encoding = "u32",
                maxBytes = 4,
                writable = false,
                applies = NvApplies.UNKNOWN,
                revert = NvRevert.UNLINK_IF_ABSENT,
            ),
        ),
        quirks: Set<String> = setOf("test_quirk"),
        maskSets: Set<String> = setOf("base", "nas"),
        unsupportedCapabilities: List<UnsupportedCapability> = emptyList(),
    ): DeviceProfileDetails = DeviceProfileDetails(
        profileId = ProfileIds.ONEPLUS13_CPH2649,
        chipsetBackend = BackendIds.QUALCOMM,
        oemExtension = REFERENCE_OEM_EXTENSION,
        nvAllowList = nvAllowList,
        backupPartitions = listOf("modemst1", "modemst2", "fsg", "fsc"),
        gpsConfPaths = listOf(GpsConfPath("/vendor/etc/gps.conf", verified = true)),
        quirks = quirks,
        maskSets = maskSets,
        noteKeys = listOf("profile_note_test"),
        unsupportedCapabilities = unsupportedCapabilities,
    )

    /**
     * The generic Qualcomm profile. Its NV allow-list is always empty: the profile class drops any
     * entries for a generic profile, so even [nvAllowList] entries passed here are not kept.
     */
    public fun genericQualcomm(nvAllowList: List<NvAllowEntry> = emptyList()): DeviceProfileDetails =
        DeviceProfileDetails(
            profileId = ProfileIds.GENERIC_QUALCOMM,
            chipsetBackend = BackendIds.QUALCOMM,
            oemExtension = null,
            nvAllowList = nvAllowList,
            backupPartitions = listOf("modemst1", "modemst2", "fsg", "fsc"),
            gpsConfPaths = emptyList(),
            quirks = emptySet(),
            maskSets = setOf("base"),
            noteKeys = emptyList(),
        )

    /** The generic AOSP profile: no modem backend access, no NV writes, no backups. */
    public fun genericAosp(nvAllowList: List<NvAllowEntry> = emptyList()): DeviceProfileDetails = DeviceProfileDetails(
        profileId = ProfileIds.GENERIC_AOSP,
        chipsetBackend = BackendIds.AOSP,
        oemExtension = null,
        nvAllowList = nvAllowList,
        backupPartitions = emptyList(),
        gpsConfPaths = emptyList(),
        quirks = emptySet(),
        maskSets = emptySet(),
        noteKeys = emptyList(),
    )
}
