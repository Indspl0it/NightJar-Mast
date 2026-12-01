package dev.nightjar.mast.dal.registry.fallback

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.profile.BackendIds
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.dal.registry.capability.ProfileInput
import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.probe.checks.ProbeFacts
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.LoadedProfile
import dev.nightjar.mast.dal.registry.profile.ProfileSelection

/**
 * What the phone says about its chipset, from the probe.
 *
 * @property socManufacturer `ro.soc.manufacturer`, or null when it is not known.
 * @property qrtrFound QRTR services that the probe found.
 * @property qrtrMissing QRTR services that the probe looked for and did not find.
 */
data class ChipsetFacts(
    val socManufacturer: String?,
    val qrtrFound: Collection<Long> = emptyList(),
    val qrtrMissing: Collection<Long> = emptyList(),
) {
    companion object {
        /** Before the probe ran: nothing is known. */
        val UNKNOWN: ChipsetFacts = ChipsetFacts(socManufacturer = null)

        /** The chipset facts of a probe result. */
        fun from(facts: ProbeFacts): ChipsetFacts =
            ChipsetFacts(facts.socManufacturer, facts.qrtrFound, facts.qrtrMissing)
    }
}

/**
 * The chipset family that picks the generic profile.
 *
 * @property id The id of a family in the chipset data (`chipsets/<id>.json`), or [OTHER] or [UNKNOWN].
 */
data class ChipsetFamily(val id: String) {
    companion object {
        /** The chipset maker is known but belongs to no family in the chipset data. */
        val OTHER: ChipsetFamily = ChipsetFamily("other")

        /** Not enough facts. The generic AOSP profile applies until the probe says more. */
        val UNKNOWN: ChipsetFamily = ChipsetFamily("unknown")
    }
}

/**
 * Sorts a phone into a [ChipsetFamily] with the families of [catalog].
 *
 * The diagnostic QRTR service decides first: a family matches when the probe saw its service, also
 * when the maker property names another family, because an OEM build can set the property to any
 * text. Without a service answer the chipset maker property decides. A maker that no family names,
 * with no service answer, is [ChipsetFamily.OTHER]. No maker and no answer is [ChipsetFamily.UNKNOWN].
 */
class ChipsetClassifier(private val catalog: ChipsetCatalog) {
    fun classify(facts: ChipsetFacts): ChipsetFamily {
        catalog.byDiagService(facts.qrtrFound)?.let { return ChipsetFamily(it.chipset) }
        catalog.byMaker(facts.socManufacturer)?.let { return ChipsetFamily(it.chipset) }
        if (!facts.socManufacturer?.trim().isNullOrEmpty()) return ChipsetFamily.OTHER
        return ChipsetFamily.UNKNOWN
    }
}

/** Whether an F3 map is active for the running modem build. The qdb matcher decides it. */
enum class F3MapState {
    /** A map that lists the loaded qdb digest is active. */
    ACTIVE,

    /** The matcher ran and no map fits the modem build. */
    NONE,

    /** The matcher has not run yet. */
    NOT_CHECKED,
}

/**
 * The profile to use after the automatic match, and the facts it adds to the capability merge.
 *
 * @property profile The profile to use, or null when even the generic profile is not in the bundle
 *   (a damaged APK). Then nothing that needs a profile may run.
 * @property profileId The id of the profile to use. For a missing generic profile it is the id
 *   that should have been used.
 * @property generic True when a generic profile applies.
 * @property family The chipset family, for Health. Null when a device profile matched, because the
 *   chipset did not decide anything then.
 * @property activeBackends The backend ids that run on this phone, in priority order.
 * @property profileInput What the profile tells the capability merge, with the generic rules
 *   added. Null when [profile] is null.
 */
data class FallbackDecision(
    val profile: LoadedProfile?,
    val profileId: String,
    val generic: Boolean,
    val family: ChipsetFamily?,
    val activeBackends: List<String>,
    val profileInput: ProfileInput?,
)

/**
 * Picks the generic profile when no device profile matches, and adds the generic rules to the
 * capability merge.
 *
 * - No match and a chipset family of the chipset data: the generic profile that the family file
 *   names (`fallback_profile`). Transports and QRTR services come from the probe, because the
 *   profile has no hints. The F3 map comes from the qdb matcher (build ID and qdb digest), never
 *   from the profile alone.
 * - No match and any other or an unknown chipset: `generic-aosp`, with the AOSP backend and the
 *   radio HAL 3 backend. The tier rules then give T4 or T5.
 * - A profile that the matcher picked only because its match block names a generic profile does
 *   not count as a match: generic profiles apply by chipset only.
 *
 * Rules added to the merge:
 * - Every NV write control is unavailable, reason [FallbackReasons.NO_VERIFIED_NV_PATHS], for a
 *   generic profile and for every profile without a writable allow-list entry.
 * - On a generic profile of a family that needs an F3 map (`uses_f3_map` in the chipset data), the F3
 *   capabilities are unavailable, reason
 *   [FallbackReasons.NO_F3_MAP_FOR_BUILD], until an F3 map is active. META and QMI capabilities
 *   are not touched.
 */
object GenericFallback {

    /** NV write controls: radio write capabilities whose id starts with this prefix. */
    const val NV_WRITE_PREFIX: String = "ctl.nv."

    /** The capabilities that need an active F3 map. */
    val F3_CAPABILITIES: List<CapabilityId> = listOf(CapabilityId("data.f3_map"))

    /** The NV write controls of the catalog. */
    val NV_WRITE_CAPABILITIES: List<CapabilityId> = CapabilityCatalog.entries
        .filter { it.radioWrite && it.id.value.startsWith(NV_WRITE_PREFIX) }
        .map { it.id }

    /**
     * Decides the profile for [selection].
     *
     * @param accepted The accepted bundled profiles. The generic profiles must be among them.
     * @param chipset The chipset facts from the probe, or [ChipsetFacts.UNKNOWN] before it.
     * @param chipsets The chipset families of the chipset data.
     * @param f3Map The state of the qdb matcher.
     */
    fun decide(
        selection: ProfileSelection,
        accepted: List<LoadedProfile>,
        chipset: ChipsetFacts,
        chipsets: ChipsetCatalog,
        f3Map: F3MapState,
    ): FallbackDecision {
        val classifier = ChipsetClassifier(chipsets)
        val chosen = selection.profile
        val realMatch = chosen != null &&
            !(selection.origin == ProfileSelection.Origin.MATCHED && ProfileIds.isGeneric(chosen.profile.profile))
        if (realMatch && chosen != null) {
            val id = chosen.profile.profile
            val generic = ProfileIds.isGeneric(id)
            return FallbackDecision(
                profile = chosen,
                profileId = id,
                generic = generic,
                family = if (generic) classifier.classify(chipset) else null,
                activeBackends = backendsFor(chosen.profile),
                profileInput = inputFor(chosen.profile, chipsets, f3Map),
            )
        }

        val family = classifier.classify(chipset)
        val id = chipsets.get(family.id)?.fallbackProfile ?: ProfileIds.GENERIC_AOSP
        val generic = accepted.firstOrNull { it.profile.profile == id }
        return FallbackDecision(
            profile = generic,
            profileId = id,
            generic = true,
            family = family,
            activeBackends = generic?.let { backendsFor(it.profile) } ?: emptyList(),
            profileInput = generic?.let { inputFor(it.profile, chipsets, f3Map) },
        )
    }

    /** The backends that run with [profile]. The AOSP backend always brings the radio HAL 3 backend. */
    fun backendsFor(profile: DeviceProfile): List<String> = when (profile.backend) {
        BackendIds.AOSP -> listOf(BackendIds.AOSP, BackendIds.IRADIO3)
        else -> listOf(profile.backend)
    }

    /**
     * What [profile] tells the merge, with the generic rules added. [chipsets] says which backends
     * need an F3 map for the modem logs.
     */
    fun inputFor(profile: DeviceProfile, chipsets: ChipsetCatalog, f3Map: F3MapState): ProfileInput {
        val base = ProfileInput.from(profile)
        val declared = LinkedHashMap(base.declared)
        val generic = ProfileIds.isGeneric(profile.profile)
        if (generic || profile.nvAllowList.none { it.writable }) {
            NV_WRITE_CAPABILITIES.forEach { declared[it] = unavailable(FallbackReasons.NO_VERIFIED_NV_PATHS) }
        }
        if (generic && chipsets.byBackend(profile.backend)?.usesF3Map == true && f3Map != F3MapState.ACTIVE) {
            F3_CAPABILITIES.forEach { declared[it] = unavailable(FallbackReasons.NO_F3_MAP_FOR_BUILD) }
        }
        return base.copy(declared = declared)
    }

    private fun unavailable(reason: String): Availability = Availability(
        status = AvailabilityStatus.UNAVAILABLE,
        reasonKey = reason,
        requiredLevel = null,
        confidence = AvailabilityConfidence.DECLARED,
    )
}

/** The reason keys that the generic rules add. */
object FallbackReasons {
    /** The profile allow-lists no modem setting that a person verified. */
    const val NO_VERIFIED_NV_PATHS: String = "cap_reason_no_verified_nv_paths"

    /** No F3 map fits the modem build of this phone. */
    const val NO_F3_MAP_FOR_BUILD: String = "cap_reason_no_f3_map_for_build"

    val all: List<String> = listOf(NO_VERIFIED_NV_PATHS, NO_F3_MAP_FOR_BUILD)
}
