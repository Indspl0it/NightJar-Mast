package dev.nightjar.mast.app.wiring.capabilities

import dev.nightjar.mast.app.wiring.logupload.ProfileLogUpload
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.NvApplies
import dev.nightjar.mast.dal.registry.profile.ProfileNvItem

/**
 * One way that NightJar can change a device setting, and the control capabilities (`ctl.*`) that
 * it supplies. Each mechanism is one provider in the capability registry. A capability that no
 * mechanism supplies keeps the registry default: not provided.
 *
 * The app contributes each mechanism with Hilt `@IntoSet`, so a new mechanism needs no change to a
 * shared list.
 */
interface ControlMechanism {
    /** The provider name in the registry and its decision trace. Unique per mechanism. */
    val id: String

    /** Every capability that this mechanism can supply. It claims each one. */
    val capabilities: Set<CapabilityId>

    /** The claim for each capability in [capabilities] with [facts]. Pure. */
    fun claims(facts: ControlFacts): Map<CapabilityId, Availability>
}

/**
 * What the app knows now about the mechanisms of this phone.
 *
 * @property rootGranted True when the root check found root access for NightJar.
 * @property bridge The state of the root bridge connection.
 * @property hookLoaded True when the phone-process hook of the LSPosed module is linked now.
 * @property brokenBinderMethods The root binder methods that threw or are missing on this phone.
 * @property profile What the device profile says about the modem settings and partitions.
 * @property sdkInt The Android API level of this phone.
 * @property oemSaModeAnswers True when the OEM 5G mode service of the profile answered a read, false
 *   when it did not or the profile has none, null while the check runs.
 * @property selectionChannelsAnswer True when the phone service answered a read of the system selection
 *   channels of a SIM through the root helper, false when it did not, null while the check runs.
 */
data class ControlFacts(
    val rootGranted: Boolean,
    val bridge: BridgeAvailabilityState,
    val hookLoaded: Boolean,
    val brokenBinderMethods: Set<String>,
    val profile: ControlProfileFacts,
    val sdkInt: Int,
    val oemSaModeAnswers: Boolean? = false,
    val selectionChannelsAnswer: Boolean? = false,
) {
    /** True when the bridge can take commands: it is up, with or without DIAG. */
    val bridgeUp: Boolean
        get() = bridge == BridgeAvailabilityState.UP || bridge == BridgeAvailabilityState.NO_DIAG
}

/**
 * The facts of the device profile that decide the bridge controls. Every fact is profile data, so
 * another phone needs only its own profile.
 *
 * @property writableSettings The allow-listed modem settings that the profile marks writable.
 * @property liveWritableSettings The writable settings that take effect without a modem restart.
 * @property backupPartitions The partitions that the profile lists for the modem backup.
 * @property nvFeatures The modem hardening features that the device data file of the profile
 *   maps to modem setting files.
 * @property liveNvFeatures The mapped features whose every file is a writable allow-list entry that
 *   the profile marks `applies: live`.
 */
data class ControlProfileFacts(
    val writableSettings: Int,
    val liveWritableSettings: Int,
    val backupPartitions: Int,
    val logUploadItems: Int = 0,
    val nvFeatures: Set<String> = emptySet(),
    val liveNvFeatures: Set<String> = emptySet(),
) {
    companion object {
        /** No profile matched this phone: nothing is allow-listed and nothing is backed up. */
        val NONE: ControlProfileFacts = ControlProfileFacts(0, 0, 0)

        /**
         * The features of [mapped] (feature ID to its file paths) whose every file is a writable
         * entry of [allowList] (the device profile allow-list) marked `applies: live`. A feature
         * without files is not live.
         */
        fun liveFeaturesOf(allowList: List<ProfileNvItem>, mapped: Map<String, List<String>>): Set<String> {
            val live = allowList
                .filter { it.writable && it.applies == NvApplies.LIVE }
                .mapTo(HashSet()) { it.path }
            return mapped.filterValues { paths -> paths.isNotEmpty() && paths.all { it in live } }.keys
        }

        /** The facts of [profile], or [NONE] when no profile matched. */
        fun of(profile: DeviceProfile?): ControlProfileFacts {
            if (profile == null) return NONE
            val writable = profile.nvAllowList.filter { it.writable && it.path.isNotBlank() }
            return ControlProfileFacts(
                writableSettings = writable.size,
                liveWritableSettings = writable.count { it.applies == NvApplies.LIVE },
                backupPartitions = profile.backupPartitions.count { it.isNotBlank() },
                logUploadItems = ProfileLogUpload.of(profile)?.let { it.packages.size + it.settings.size } ?: 0,
            )
        }
    }
}

/** Reason keys of the control mechanisms. Text in `strings_registry_reasons.xml`. */
object ControlReasons {
    /** The root bridge is not connected now. */
    const val BRIDGE_NOT_CONNECTED: String = "cap_reason_bridge_not_connected"

    /** The device profile does not list what the feature needs. */
    const val PROFILE_NO_ENTRY: String = "cap_reason_profile_no_entry"

    /** The feature needs a newer Android version. */
    const val ANDROID_TOO_OLD: String = "cap_reason_android_too_old"

    /** No installed action uses the capability, so NightJar cannot change the setting yet. */
    const val NO_ACTION: String = "cap_reason_no_action"

    /**
     * The device profile does not prove that the setting takes effect at once (`applies: live`) for
     * every file of the feature, and the feature ships only with a proven live restore.
     */
    const val RESTORE_NOT_PROVEN: String = "cap_reason_restore_not_proven"

    /** This phone has no path for the requests of the feature, so NightJar cannot implement it here. */
    const val NOT_IMPLEMENTED: String = "cap_reason_not_implemented"

    /** The bridge runs, but the modem has no DIAG service. Same key as the bridge health overrides. */
    const val NO_DIAG: String = "cap_reason_no_diag"
}

/** The claims that the control mechanisms give. */
object ControlClaims {
    /** The mechanism is present. A later failed call turns it off through a failed runtime probe. */
    val AVAILABLE: Availability = Availability(
        status = AvailabilityStatus.AVAILABLE,
        reasonKey = MergeReasons.AVAILABLE,
        requiredLevel = null,
        confidence = AvailabilityConfidence.DECLARED,
    )

    /** The mechanism needs root access, which NightJar does not have. */
    val NEEDS_ROOT: Availability = Availability(
        status = AvailabilityStatus.NEEDS_INSTALL,
        reasonKey = CapabilityReasons.NEEDS_ROOT,
        requiredLevel = InstallLevel.L1,
        confidence = AvailabilityConfidence.INFERRED,
    )

    /** The mechanism needs the phone-process hook of the LSPosed module, which is not loaded. */
    val NEEDS_HOOK: Availability = Availability(
        status = AvailabilityStatus.NEEDS_INSTALL,
        reasonKey = CapabilityReasons.NEEDS_LSPOSED,
        requiredLevel = InstallLevel.L3,
        confidence = AvailabilityConfidence.INFERRED,
    )

    /** The app has no implementation of this mechanism in this build. */
    val NOT_PROVIDED: Availability = Availability(
        status = AvailabilityStatus.UNAVAILABLE,
        reasonKey = MergeReasons.NOT_PROVIDED,
        requiredLevel = null,
        confidence = AvailabilityConfidence.DECLARED,
    )

    /** The mechanism may be present, but no installed action uses it: a switch would do nothing. */
    val NO_ACTION: Availability = Availability(
        status = AvailabilityStatus.UNAVAILABLE,
        reasonKey = ControlReasons.NO_ACTION,
        requiredLevel = null,
        confidence = AvailabilityConfidence.DECLARED,
    )

    /** A call of the mechanism threw or its method is missing on this phone. */
    val PROBE_FAILED: Availability = Availability(
        status = AvailabilityStatus.UNAVAILABLE,
        reasonKey = MergeReasons.PROBE_FAILED,
        requiredLevel = null,
        confidence = AvailabilityConfidence.PROBED,
    )

    /** The state is not known yet, for example while the bridge connects. Never usable. */
    fun waiting(reasonKey: String): Availability = Availability(
        status = AvailabilityStatus.UNVERIFIED,
        reasonKey = reasonKey,
        requiredLevel = null,
        confidence = AvailabilityConfidence.INFERRED,
    )

    /** A fact of this phone or its profile rules the mechanism out. */
    fun unavailable(reasonKey: String): Availability = Availability(
        status = AvailabilityStatus.UNAVAILABLE,
        reasonKey = reasonKey,
        requiredLevel = null,
        confidence = AvailabilityConfidence.DECLARED,
    )
}
