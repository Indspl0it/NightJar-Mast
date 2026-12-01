package dev.nightjar.mast.dal.api.profile

/**
 * The fields of the matched device profile that core code reads.
 *
 * It has no transport details: no channel names, service numbers, endpoints or database paths.
 * Those stay in the backend that talks to the modem.
 *
 * A generic profile ([isGeneric]) never allows an NV write: [nvAllowList] is empty for it, also
 * when the profile file lists entries.
 *
 * Every list and set is a copy, so a later change to the arguments does not change the view.
 *
 * @param profileId The profile identifier, for example [ProfileIds.ONEPLUS13_CPH2649].
 * @param chipsetBackend The chipset backend identifier, for example [BackendIds.QUALCOMM].
 * @param oemExtension The OEM extension name, or null when the profile names none.
 * @param nvAllowList The modem file paths that the guarded writer may change, as the profile lists
 *   them. A generic profile drops them.
 * @param backupPartitions The partitions that the backup step copies before any write.
 * @param gpsConfPaths The GNSS configuration files.
 * @param quirks The device quirk names, for example `nv_write_needs_restart`.
 * @param maskSets The names of the modem log mask sets, for example `minimal`, `standard`, `research`.
 * @param noteKeys The keys of the device notes that the Device check screen shows.
 * @param unsupportedCapabilities The capabilities that this phone does not support, each with the
 *   reason. The default is none. An additive field: the API level does not change.
 * @since apiLevel 1
 */
public class DeviceProfileDetails(
    public val profileId: String,
    public val chipsetBackend: String,
    public val oemExtension: String?,
    nvAllowList: List<NvAllowEntry>,
    backupPartitions: List<String>,
    gpsConfPaths: List<GpsConfPath>,
    quirks: Set<String>,
    maskSets: Set<String>,
    noteKeys: List<String>,
    unsupportedCapabilities: List<UnsupportedCapability> = emptyList(),
) {
    /** True for a generic profile. A generic profile allows no NV writes. */
    public val isGeneric: Boolean = ProfileIds.isGeneric(profileId)

    /** The modem file paths that the guarded writer may change. Always empty for a generic profile. */
    public val nvAllowList: List<NvAllowEntry> = if (isGeneric) emptyList() else nvAllowList.toList()

    /** The partitions that the backup step copies before any write. */
    public val backupPartitions: List<String> = backupPartitions.toList()

    /** The GNSS configuration files. */
    public val gpsConfPaths: List<GpsConfPath> = gpsConfPaths.toList()

    /** The device quirk names. */
    public val quirks: Set<String> = quirks.toSet()

    /** The names of the modem log mask sets. */
    public val maskSets: Set<String> = maskSets.toSet()

    /** The keys of the device notes. */
    public val noteKeys: List<String> = noteKeys.toList()

    /**
     * The capabilities that this phone does not support, in profile order, one entry per capability
     * ID. A later entry for an ID that an earlier entry already names is dropped.
     *
     * @since apiLevel 1 (additive field)
     */
    public val unsupportedCapabilities: List<UnsupportedCapability> =
        unsupportedCapabilities.distinctBy { it.id }

    /**
     * The entry for the capability [id], or null when the profile does not list it as unsupported.
     *
     * @since apiLevel 1 (additive field)
     */
    public fun unsupportedCapability(id: String): UnsupportedCapability? =
        unsupportedCapabilities.firstOrNull { it.id == id }

    /** The allow-list entry for [path], or null when the path is not on the allow-list. */
    public fun nvEntry(path: String): NvAllowEntry? = nvAllowList.firstOrNull { it.path == path }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceProfileDetails) return false
        return profileId == other.profileId &&
            chipsetBackend == other.chipsetBackend &&
            oemExtension == other.oemExtension &&
            nvAllowList == other.nvAllowList &&
            backupPartitions == other.backupPartitions &&
            gpsConfPaths == other.gpsConfPaths &&
            quirks == other.quirks &&
            maskSets == other.maskSets &&
            noteKeys == other.noteKeys &&
            unsupportedCapabilities == other.unsupportedCapabilities
    }

    override fun hashCode(): Int {
        var result = profileId.hashCode()
        result = 31 * result + chipsetBackend.hashCode()
        result = 31 * result + (oemExtension?.hashCode() ?: 0)
        result = 31 * result + nvAllowList.hashCode()
        result = 31 * result + backupPartitions.hashCode()
        result = 31 * result + gpsConfPaths.hashCode()
        result = 31 * result + quirks.hashCode()
        result = 31 * result + maskSets.hashCode()
        result = 31 * result + noteKeys.hashCode()
        result = 31 * result + unsupportedCapabilities.hashCode()
        return result
    }

    override fun toString(): String =
        "DeviceProfileDetails(profileId=$profileId, chipsetBackend=$chipsetBackend, oemExtension=$oemExtension, " +
            "isGeneric=$isGeneric, nvAllowList=${nvAllowList.size} entries, quirks=$quirks, maskSets=$maskSets, " +
            "unsupportedCapabilities=${unsupportedCapabilities.size} entries)"
}

/**
 * A capability that the matched device profile lists as not supported on this phone.
 *
 * The phone is known to lack it, so it is a neutral fact, never a fault: a screen shows the
 * capability as not available on this phone, and the status stays calm.
 *
 * @property id The capability ID, for example `ctl.cipher.require`.
 * @property reason The reason key of a string resource that tells why, for example
 *   `cap_reason_modem_unsupported`.
 * @throws IllegalArgumentException when [id] or [reason] is blank.
 * @since apiLevel 1 (additive field)
 */
public data class UnsupportedCapability(public val id: String, public val reason: String) {
    init {
        require(id.isNotBlank()) { "An unsupported capability needs an ID." }
        require(reason.isNotBlank()) { "An unsupported capability needs a reason key." }
    }
}

/**
 * One modem file path that the guarded writer may change on this device.
 *
 * @property path The canonical modem file path.
 * @property encoding The value encoding name, for example `u8_bool`.
 * @property maxBytes The largest value in bytes that the guarded writer may write.
 * @property writable False makes the entry read-only.
 * @property applies When a change takes effect.
 * @property revert How a change is reverted.
 * @throws IllegalArgumentException when [path] is blank or [maxBytes] is not positive.
 * @since apiLevel 1
 */
public data class NvAllowEntry(
    public val path: String,
    public val encoding: String,
    public val maxBytes: Int,
    public val writable: Boolean,
    public val applies: NvApplies,
    public val revert: NvRevert,
) {
    init {
        require(path.isNotBlank()) { "An allow-list entry needs a path." }
        require(maxBytes > 0) { "The largest value size must be positive: $maxBytes" }
    }
}

/**
 * When a change to a modem file takes effect.
 *
 * @since apiLevel 1
 */
public enum class NvApplies {
    /** At once. */
    LIVE,

    /** After the next modem restart. */
    ON_MODEM_RESTART,

    /** Not known. Core code treats it as "after the next modem restart". */
    UNKNOWN,
}

/**
 * How a change to a modem file is reverted.
 *
 * @since apiLevel 1
 */
public enum class NvRevert {
    /** Write the saved previous value back. */
    RESTORE_PREV,

    /** Remove the file, because it did not exist before the change. */
    UNLINK_IF_ABSENT,
}

/**
 * A GNSS configuration file.
 *
 * @property path The absolute file path.
 * @property verified True when a person verified the file on this device. The default is false.
 * @since apiLevel 1
 */
public data class GpsConfPath(public val path: String, public val verified: Boolean = false)
