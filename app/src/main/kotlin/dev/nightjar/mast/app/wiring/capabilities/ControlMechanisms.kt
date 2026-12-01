package dev.nightjar.mast.app.wiring.capabilities

import dev.nightjar.mast.app.wiring.rootbinder.RootBinderCapabilityOverrides
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest

/**
 * The OEM 5G mode service of the device profile (on OPLUS phones `oplus_telephony_ext`), called
 * through the root shell, or on other phones N1 mode of the radio HAL. It gives the N1 mode control.
 *
 * - No root: the capability needs root.
 * - The check of the service still runs: not usable yet.
 * - The profile has no 5G mode data, or the service did not answer a read: unavailable.
 * - Else available.
 */
object OemSaModeControls : ControlMechanism {
    private val N1_MODE = CapabilityId("ctl.n1.mode")

    override val id: String = "control_oem_sa_mode"

    override val capabilities: Set<CapabilityId> = setOf(N1_MODE)

    override fun claims(facts: ControlFacts): Map<CapabilityId, Availability> {
        val claim = when {
            !facts.rootGranted -> ControlClaims.NEEDS_ROOT
            facts.oemSaModeAnswers == null -> ControlClaims.waiting(MergeReasons.PROBE_INCONCLUSIVE)
            facts.oemSaModeAnswers == true -> ControlClaims.AVAILABLE
            else -> ControlClaims.PROBE_FAILED
        }
        return mapOf(N1_MODE to claim)
    }
}

/**
 * The root binder of the app: a helper process that runs as root calls the telephony and IMS
 * binder methods (allowed network types, null cipher, identifier disclosure, VoLTE, Wi-Fi
 * calling). It needs root access only. It does not claim N1 mode: the phone service has no N1 mode
 * method, only the radio HAL has one ([OemSaModeControls] gives the 5G mode where an OEM service has
 * it).
 *
 * - No root: each capability needs root.
 * - A binder method that threw or is missing makes its capability fail. The network-type blocks
 *   use the allowed-network-types methods, so they fail with them.
 * - Identifier disclosure needs Android 15 (API level 35) or later.
 * - Else each capability is available.
 *
 * The catalog keeps its install levels: a capability that needs the boot module still shows
 * "needs boot module" without it.
 */
object RootBinderControls : ControlMechanism {
    private val ALLOWED_TYPES = CapabilityId("ctl.net_type.allowed_types")
    private val DISABLE_2G = CapabilityId("ctl.net_type.disable_2g")
    private val DISABLE_3G = CapabilityId("ctl.net_type.disable_3g")
    private val TRANSPARENCY = CapabilityId("ctl.transparency.enable")

    /** The first Android API level with the identifier disclosure methods (Android 15). */
    const val TRANSPARENCY_MIN_SDK: Int = 35

    private val NETWORK_TYPE: Set<CapabilityId> = setOf(ALLOWED_TYPES, DISABLE_2G, DISABLE_3G)

    override val id: String = "control_root_binder"

    override val capabilities: Set<CapabilityId> = linkedSetOf(
        ALLOWED_TYPES,
        DISABLE_2G,
        DISABLE_3G,
        CapabilityId("ctl.cipher.require"),
        TRANSPARENCY,
        CapabilityId("ctl.ims.volte"),
        CapabilityId("ctl.ims.vowifi"),
    )

    override fun claims(facts: ControlFacts): Map<CapabilityId, Availability> {
        if (!facts.rootGranted) return capabilities.associateWith { ControlClaims.NEEDS_ROOT }
        val broken = RootBinderCapabilityOverrides.capabilitiesOf(facts.brokenBinderMethods)
        val networkTypeBroken = ALLOWED_TYPES in broken
        return capabilities.associateWith { capability ->
            when {
                capability in broken -> ControlClaims.PROBE_FAILED
                capability in NETWORK_TYPE && networkTypeBroken -> ControlClaims.PROBE_FAILED
                capability == TRANSPARENCY && facts.sdkInt < TRANSPARENCY_MIN_SDK ->
                    ControlClaims.unavailable(ControlReasons.ANDROID_TOO_OLD)
                else -> ControlClaims.AVAILABLE
            }
        }
    }
}

/**
 * The guarded writer and the read commands of the root bridge: modem setting writes and deletes on
 * the bridge allow-list, the partition backup and the DIAG log mask.
 *
 * - No root: each capability needs root.
 * - Bridge not connected: each capability waits for the bridge. It is never usable then.
 * - Modem setting write and delete: the device profile must mark at least one allow-listed setting
 *   writable; a live write needs one that takes effect without a modem restart.
 * - Partition backup: the device profile must list at least one partition.
 * - DIAG log mask: the bridge must report the DIAG service.
 */
object BridgeWriterControls : ControlMechanism {
    private val NV_WRITE = CapabilityId("ctl.nv.write")
    private val NV_DELETE = CapabilityId("ctl.nv.delete")
    private val NV_WRITE_LIVE = CapabilityId("ctl.nv.write_live")
    private val BACKUP = CapabilityId("ctl.backup.partitions")
    private val DIAG_MASK = CapabilityId("ctl.diag.mask")

    override val id: String = "control_bridge_writer"

    override val capabilities: Set<CapabilityId> = linkedSetOf(NV_WRITE, NV_DELETE, NV_WRITE_LIVE, BACKUP, DIAG_MASK)

    override fun claims(facts: ControlFacts): Map<CapabilityId, Availability> {
        if (!facts.rootGranted) return capabilities.associateWith { ControlClaims.NEEDS_ROOT }
        if (!facts.bridgeUp) {
            return capabilities.associateWith { ControlClaims.waiting(ControlReasons.BRIDGE_NOT_CONNECTED) }
        }
        val profile = facts.profile
        return capabilities.associateWith { capability ->
            val present = when (capability) {
                NV_WRITE, NV_DELETE -> profile.writableSettings > 0
                NV_WRITE_LIVE -> profile.liveWritableSettings > 0
                BACKUP -> profile.backupPartitions > 0
                else -> true
            }
            when {
                capability == DIAG_MASK && facts.bridge != BridgeAvailabilityState.UP ->
                    ControlClaims.unavailable(ControlReasons.NO_DIAG)
                !present -> ControlClaims.unavailable(ControlReasons.PROFILE_NO_ENTRY)
                else -> ControlClaims.AVAILABLE
            }
        }
    }
}

/**
 * The modem restart of the app: fixed root scripts that stop and start the modem remote processor.
 * It needs root access only. A restart never waits for a call.
 */
object ModemRestartControls : ControlMechanism {
    override val id: String = "control_modem_restart"

    override val capabilities: Set<CapabilityId> = setOf(CapabilityId("ctl.modem.restart"))

    override fun claims(facts: ControlFacts): Map<CapabilityId, Availability> =
        capabilities.associateWith { if (facts.rootGranted) ControlClaims.AVAILABLE else ControlClaims.NEEDS_ROOT }
}

/**
 * A control whose device port the app binds or not in this build, for example the log upload device.
 *
 * - Port not bound: not provided, because the app has nothing that can make the change.
 * - [Needs.ROOT]: available with root access, else it needs root.
 * - [Needs.HOOK]: available while the phone-process hook is loaded, else it needs the hook.
 *
 * @param id The provider name in the registry. Unique per mechanism.
 * @param capabilities The capabilities that the port supplies.
 * @param bound True when the app binds the port in this build.
 * @param needs What the port needs to work.
 */
class PortControls(
    override val id: String,
    override val capabilities: Set<CapabilityId>,
    private val bound: Boolean,
    private val needs: Needs,
    private val profileHas: (ControlProfileFacts) -> Boolean = { true },
) : ControlMechanism {
    /** What a port needs to work. */
    enum class Needs {
        /** Root access. */
        ROOT,

        /** The phone-process hook of the LSPosed module. */
        HOOK,
    }

    override fun claims(facts: ControlFacts): Map<CapabilityId, Availability> {
        val claim = when {
            !bound -> ControlClaims.NOT_PROVIDED
            !profileHas(facts.profile) -> ControlClaims.unavailable(ControlReasons.PROFILE_NO_ENTRY)
            needs == Needs.ROOT && !facts.rootGranted -> ControlClaims.NEEDS_ROOT
            needs == Needs.HOOK && !facts.hookLoaded -> ControlClaims.NEEDS_HOOK
            else -> ControlClaims.AVAILABLE
        }
        return capabilities.associateWith { claim }
    }
}

/**
 * The system selection channels of the Android framework (`getSystemSelectionChannels` and
 * `setSystemSelectionChannels`), called through the root helper. They give the band preference on
 * every chipset: the allowed bands and channels of a SIM.
 *
 * - No root: the capability needs root.
 * - The read check still runs: not usable yet.
 * - A binder method of the two that threw or is missing, or a read that no SIM answered: unavailable.
 * - Else available.
 */
object SelectionChannelControls : ControlMechanism {
    private val BAND_PREFERENCE = CapabilityId("ctl.band.preference")

    override val id: String = "control_selection_channels"

    override val capabilities: Set<CapabilityId> = setOf(BAND_PREFERENCE)

    override fun claims(facts: ControlFacts): Map<CapabilityId, Availability> {
        val broken = facts.brokenBinderMethods
        val claim = when {
            !facts.rootGranted -> ControlClaims.NEEDS_ROOT
            RootBinderRequest.SELECTION_GETTER in broken || RootBinderRequest.SELECTION_SETTER in broken ->
                ControlClaims.PROBE_FAILED
            facts.selectionChannelsAnswer == null -> ControlClaims.waiting(MergeReasons.PROBE_INCONCLUSIVE)
            facts.selectionChannelsAnswer == true -> ControlClaims.AVAILABLE
            else -> ControlClaims.PROBE_FAILED
        }
        return mapOf(BAND_PREFERENCE to claim)
    }
}
