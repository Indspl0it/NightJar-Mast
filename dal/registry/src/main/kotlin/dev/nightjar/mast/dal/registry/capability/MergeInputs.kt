package dev.nightjar.mast.dal.registry.capability

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityKind
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.registry.profile.DeviceProfile

/** The kind of plug-in that supplies capabilities to the merge. */
enum class ProviderKind {
    /** A device backend, for example the bridge or the framework backend. */
    BACKEND,

    /** An OEM extension. */
    OEM_EXTENSION,
}

/** Why a provider probe gave no normal result. */
enum class ProviderProbeFailure {
    /** The probe did not finish in its time limit. */
    TIMEOUT,

    /** The probe threw an error. */
    ERROR,
}

/**
 * What one backend or OEM extension says about its capabilities.
 *
 * @property meta The registration data of the plug-in. Only IDs in [PluginMeta.provides] are merged.
 * @property kind The kind of plug-in.
 * @property claims The probe or declaration result of the plug-in, per capability. A capability in
 *   [PluginMeta.provides] without a claim counts as declared but not confirmed.
 * @property active False when the plug-in does not apply to this phone, for example an extension
 *   whose device family does not match. The merge then ignores all its claims.
 * @property probeFailure Set when the probe of the plug-in timed out or failed.
 */
data class ProviderInput(
    val meta: PluginMeta,
    val kind: ProviderKind,
    val claims: Map<CapabilityId, Availability> = emptyMap(),
    val active: Boolean = true,
    val probeFailure: ProviderProbeFailure? = null,
)

/** The result of one runtime probe for one capability. */
sealed interface ProbeOutcome {
    /** The probe confirmed that the capability works. */
    data object Passed : ProbeOutcome

    /** The capability works with reduced coverage or accuracy. */
    data class Degraded(val reasonKey: String) : ProbeOutcome

    /** The probe failed, for example because a platform API threw an error. */
    data class Failed(val reasonKey: String) : ProbeOutcome

    /** The probe gave no clear result, for example because it timed out. */
    data class Inconclusive(val reasonKey: String) : ProbeOutcome
}

/**
 * One runtime probe result.
 *
 * @property probeId A stable name of the probe, for example `iradio_cipher_api`. It is the
 *   provider name when a passed probe is the only source of a capability.
 */
data class RuntimeProbe(val probeId: String, val outcome: ProbeOutcome)

/**
 * The install state of the app.
 *
 * @property level The installed level, or null when it is not known yet. Unknown never counts as
 *   installed.
 * @property hookLoaded True only when the phone-process hook of the LSPosed module is loaded now.
 */
data class InstallState(val level: InstallLevel?, val hookLoaded: Boolean)

/**
 * What the selected device profile says.
 *
 * @property profileId The profile name, for logs and the decision trace.
 * @property declared The statuses that the profile declares, per capability.
 */
data class ProfileInput(
    val profileId: String,
    val declared: Map<CapabilityId, Availability> = emptyMap(),
) {
    companion object {
        /**
         * Reads the facts that [profile] gives about capabilities:
         * - when its modem logs are encrypted for every network type (the profile value, with the
         *   per-type values on top), each capability that only plain modem logs supply is unavailable.
         *   One network type in plain text is enough to keep them
         * - when it names no OEM extension, each catalog `oem.*` capability is unavailable
         * - each capability in [DeviceProfile.unsupportedCapabilities] is unavailable, with the reason
         *   that the profile gives. This is a neutral fact about the phone, not a fault. It wins over
         *   the two rules above, because the profile names the capability on purpose.
         *
         * A capability ID that no part of NightJar knows is ignored later by the merge, and the
         * decision trace records it.
         */
        fun from(profile: DeviceProfile): ProfileInput {
            val declared = LinkedHashMap<CapabilityId, Availability>()
            if (profile.allOtaEncrypted) {
                CapabilityCatalog.entries
                    .filter { it.typicalTiers == PLAIN_LOG_TIERS }
                    .forEach { declared[it.id] = declaredUnavailable(CapabilityReasons.T2_ONLY) }
            }
            if (profile.oemExtension.isNullOrBlank()) {
                CapabilityCatalog.ofKind(CapabilityKind.OEM)
                    .forEach { declared[it.id] = declaredUnavailable(CapabilityReasons.OEM_ABSENT) }
            }
            profile.unsupportedCapabilities.forEach { entry ->
                val id = CapabilityId.parseOrNull(entry.id) ?: return@forEach
                declared[id] = declaredUnavailable(entry.reason.reasonKey)
            }
            return ProfileInput(profileId = profile.profile, declared = declared)
        }

        private val PLAIN_LOG_TIERS: Set<Tier> = setOf(Tier.T2)

        private fun declaredUnavailable(reason: String): Availability = Availability(
            status = AvailabilityStatus.UNAVAILABLE,
            reasonKey = reason,
            requiredLevel = null,
            confidence = AvailabilityConfidence.DECLARED,
        )
    }
}

/**
 * Every input of one merge.
 *
 * @property providers The backends and OEM extensions. Their order does not change the result.
 * @property profile The selected device profile, or null when none is selected yet.
 * @property runtime The runtime probe results, per capability.
 * @property install The install state.
 * @property coreApiLevel The core plug-in API level. A plug-in whose range does not contain it is refused.
 */
data class MergeInputs(
    val providers: List<ProviderInput> = emptyList(),
    val profile: ProfileInput? = null,
    val runtime: Map<CapabilityId, RuntimeProbe> = emptyMap(),
    val install: InstallState = InstallState(level = null, hookLoaded = false),
    val coreApiLevel: Int = CORE_API_LEVEL,
) {
    companion object {
        /** The inputs before anything is known. Every capability is then not provided. */
        val EMPTY: MergeInputs = MergeInputs()
    }
}
