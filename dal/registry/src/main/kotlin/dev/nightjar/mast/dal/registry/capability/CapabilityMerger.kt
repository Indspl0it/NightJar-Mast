package dev.nightjar.mast.dal.registry.capability

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityKind
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel

/**
 * Merges backend claims, OEM extensions, the device profile, runtime probes and the install
 * state into exactly one [MergedAvailability] per capability.
 *
 * The merge is a pure function. The same inputs, in any provider order, give the same result.
 *
 * Precedence for one capability, strongest first:
 * 1. A runtime probe that failed: unavailable, with the probe reason.
 * 2. The providers (backends, extensions and passed runtime probes) are alternatives. The usable
 *    claim with the highest confidence supplies the capability, the other usable claims are
 *    fallbacks. Equal confidence: available before degraded, then backend, extension, probe, then
 *    name. When no claim is usable, the claim with the highest confidence decides, and on equal
 *    confidence the most restrictive one. With no claim at all, a profile declaration gives at best
 *    "unverified", and with no input at all the status is unavailable, reason not provided.
 * 3. Restrictions, each applied only when it is more restrictive than the status so far: a degraded
 *    or inconclusive runtime probe, the profile declaration, an install level below the level the
 *    capability needs (or an unknown install level), and an LSPosed hook that is not loaded for a
 *    capability that needs level L3.
 *
 * Restrictiveness, least first: available, degraded, unverified, needs permission, needs install,
 * unavailable. A conflict between kinds of input always resolves to the more restrictive status.
 * Nothing in step 3 can make a capability usable.
 */
object CapabilityMerger {
    /** The most providers that one merge accepts. */
    const val MAX_PROVIDERS: Int = 64

    /** The most capabilities that one provider can claim. */
    const val MAX_CLAIMS_PER_PROVIDER: Int = 512

    /** The most runtime probe results that one merge accepts. */
    const val MAX_RUNTIME_PROBES: Int = 512

    /** The most profile declarations that one merge accepts. */
    const val MAX_PROFILE_DECLARATIONS: Int = 512

    /** The most OEM capabilities outside the catalog that one merge accepts. */
    const val MAX_VENDOR_CAPABILITIES: Int = 256

    /** The most refused plug-ins, and separately the most ignored inputs, that a report lists. */
    const val MAX_RECORDED: Int = 64

    /** The longest plug-in or probe name that the merge accepts. */
    const val MAX_NAME_LENGTH: Int = 128

    /** The level that an OEM capability outside the catalog needs. Its source is the hook. */
    val VENDOR_CAPABILITY_LEVEL: InstallLevel = InstallLevel.L3

    /** Merges [inputs]. This function does not throw for any input. */
    fun merge(inputs: MergeInputs): MergeResult {
        val recorder = Recorder()
        val providers = acceptProviders(inputs, recorder)
        val vendorIds = acceptVendorIds(providers, recorder)
        val isKnown = { id: CapabilityId -> id in CapabilityCatalog || id in vendorIds }
        val candidates = collectClaims(providers, isKnown, recorder)
        val runtime = acceptRuntime(inputs.runtime, isKnown, recorder)
        val profile = inputs.profile
        val profileName = profile?.profileId?.let(::boundedName) ?: "profile"
        val declared = profile?.let { acceptDeclarations(it, profileName, isKnown, recorder) }.orEmpty()

        val ids = CapabilityCatalog.entries.map { it.id } + vendorIds
        val availability = LinkedHashMap<CapabilityId, MergedAvailability>(ids.size * 2)
        val decisions = LinkedHashMap<CapabilityId, List<DecisionStep>>(ids.size * 2)
        for (id in ids) {
            val decision = Decision(
                id = id,
                required = CapabilityCatalog[id]?.minInstallLevel ?: VENDOR_CAPABILITY_LEVEL,
                candidates = candidates[id].orEmpty(),
                runtime = runtime[id],
                profileClaim = declared[id],
                profileName = profileName,
                install = inputs.install,
            )
            availability[id] = decision.result
            decisions[id] = decision.steps
        }
        val report = MergeReport(
            decisions = decisions,
            rejectedPlugins = recorder.rejected,
            ignoredInputs = recorder.ignored,
            droppedCount = recorder.dropped,
        )
        return MergeResult(availability, report)
    }

    /** One provider that passed every check. */
    private class Accepted(val input: ProviderInput) {
        val id: String get() = input.meta.id
        val source: DecisionSource
            get() = when (input.kind) {
                ProviderKind.BACKEND -> DecisionSource.BACKEND
                ProviderKind.OEM_EXTENSION -> DecisionSource.OEM_EXTENSION
            }
    }

    /** One provider or probe claim for one capability. */
    private class Candidate(val source: DecisionSource, val sourceId: String, val availability: Availability)

    /** Collects refused plug-ins and ignored inputs, bounded, and counts what it cannot list. */
    private class Recorder {
        val rejected = ArrayList<PluginRejected>()
        val ignored = ArrayList<IgnoredInput>()
        var dropped = 0
            private set

        fun reject(entry: PluginRejected) {
            if (rejected.size < MAX_RECORDED) rejected += entry else dropped = dropped.saturatingInc()
        }

        fun ignore(sourceId: String, capability: String?, cause: IgnoreCause) {
            if (ignored.size < MAX_RECORDED) {
                ignored += IgnoredInput(boundedName(sourceId), capability?.take(MAX_NAME_LENGTH), cause)
            } else {
                dropped = dropped.saturatingInc()
            }
        }
    }

    /**
     * Checks name, API range, activity, duplicates and the provider limit, in that order. Sorting by
     * name first makes the result independent of the input order.
     */
    private fun acceptProviders(inputs: MergeInputs, recorder: Recorder): List<Accepted> {
        val compatible = ArrayList<ProviderInput>()
        for (provider in inputs.providers.sortedWith(PROVIDER_ORDER)) {
            val meta = provider.meta
            when {
                !isValidName(meta.id) -> recorder.ignore(meta.id, null, IgnoreCause.INVALID_NAME)

                inputs.coreApiLevel !in meta.apiLevels ->
                    recorder.reject(PluginRejected(meta.id, meta.version, meta.apiLevels, inputs.coreApiLevel))

                !provider.active -> recorder.ignore(meta.id, null, IgnoreCause.PROVIDER_INACTIVE)

                else -> compatible += provider
            }
        }
        val unique = ArrayList<ProviderInput>()
        for ((_, group) in compatible.groupBy { it.meta.id }) {
            // The group is sorted by version, highest first. A tie on the highest version leaves no
            // safe choice, so every copy is ignored.
            val first = group.first()
            val tie = group.size > 1 && group[1].meta.version == first.meta.version
            if (!tie) unique += first
            group.drop(if (tie) 0 else 1).forEach { recorder.ignore(it.meta.id, null, IgnoreCause.DUPLICATE_PLUGIN) }
        }
        unique.drop(MAX_PROVIDERS).forEach { recorder.ignore(it.meta.id, null, IgnoreCause.OVER_LIMIT) }
        return unique.take(MAX_PROVIDERS).map(::Accepted)
    }

    /** The OEM capabilities outside the catalog that accepted providers list, sorted and bounded. */
    private fun acceptVendorIds(providers: List<Accepted>, recorder: Recorder): Set<CapabilityId> {
        val all = providers
            .flatMap { p -> p.input.meta.provides.map { p.id to it } }
            .filter { (_, id) -> id.kind == CapabilityKind.OEM && id !in CapabilityCatalog }
            .sortedWith(compareBy({ it.second.value }, { it.first }))
        val kept = LinkedHashSet<CapabilityId>()
        for ((providerId, id) in all) {
            if (id in kept) continue
            if (kept.size < MAX_VENDOR_CAPABILITIES) {
                kept += id
            } else {
                recorder.ignore(providerId, id.value, IgnoreCause.OVER_LIMIT)
            }
        }
        return kept
    }

    /** The claims of every accepted provider, per capability. */
    private fun collectClaims(
        providers: List<Accepted>,
        isKnown: (CapabilityId) -> Boolean,
        recorder: Recorder,
    ): Map<CapabilityId, List<Candidate>> {
        val out = HashMap<CapabilityId, MutableList<Candidate>>()
        for (provider in providers) {
            val meta = provider.input.meta
            val ids = (meta.provides + provider.input.claims.keys).sortedBy { it.value }
            ids.drop(MAX_CLAIMS_PER_PROVIDER).forEach { recorder.ignore(meta.id, it.value, IgnoreCause.OVER_LIMIT) }
            for (id in ids.take(MAX_CLAIMS_PER_PROVIDER)) {
                when {
                    id !in meta.provides -> recorder.ignore(meta.id, id.value, IgnoreCause.NOT_IN_PROVIDES)

                    !isKnown(id) -> recorder.ignore(meta.id, id.value, IgnoreCause.UNKNOWN_CAPABILITY)

                    else -> {
                        val claim = provider.input.claims[id]?.let { normalize(it, id) } ?: declaredUnverified()
                        out.getOrPut(id) { ArrayList() } += Candidate(provider.source, meta.id, claim)
                    }
                }
            }
        }
        return out
    }

    private fun acceptRuntime(
        runtime: Map<CapabilityId, RuntimeProbe>,
        isKnown: (CapabilityId) -> Boolean,
        recorder: Recorder,
    ): Map<CapabilityId, RuntimeProbe> {
        val sorted = runtime.entries.sortedBy { it.key.value }
        sorted.drop(MAX_RUNTIME_PROBES).forEach {
            recorder.ignore(it.value.probeId, it.key.value, IgnoreCause.OVER_LIMIT)
        }
        val out = HashMap<CapabilityId, RuntimeProbe>()
        for ((id, probe) in sorted.take(MAX_RUNTIME_PROBES)) {
            when {
                !isValidName(probe.probeId) -> recorder.ignore(probe.probeId, id.value, IgnoreCause.INVALID_NAME)
                !isKnown(id) -> recorder.ignore(probe.probeId, id.value, IgnoreCause.UNKNOWN_CAPABILITY)
                else -> out[id] = probe
            }
        }
        return out
    }

    private fun acceptDeclarations(
        profile: ProfileInput,
        profileName: String,
        isKnown: (CapabilityId) -> Boolean,
        recorder: Recorder,
    ): Map<CapabilityId, Availability> {
        val sorted = profile.declared.entries.sortedBy { it.key.value }
        sorted.drop(MAX_PROFILE_DECLARATIONS).forEach {
            recorder.ignore(profileName, it.key.value, IgnoreCause.OVER_LIMIT)
        }
        val out = HashMap<CapabilityId, Availability>()
        for ((id, availability) in sorted.take(MAX_PROFILE_DECLARATIONS)) {
            if (isKnown(id)) {
                out[id] = normalize(availability, id)
            } else {
                recorder.ignore(profileName, id.value, IgnoreCause.UNKNOWN_CAPABILITY)
            }
        }
        return out
    }

    /** The decision for one capability. The constructor computes [result] and [steps]. */
    private class Decision(
        id: CapabilityId,
        private val required: InstallLevel,
        candidates: List<Candidate>,
        runtime: RuntimeProbe?,
        profileClaim: Availability?,
        private val profileName: String,
        install: InstallState,
    ) {
        val steps = ArrayList<DecisionStep>()
        private var current: Availability = catalogDefault(id)
        private var decidedBy = DecisionSource.CATALOG
        private var providedBy: String? = null
        private var fallbacks: List<String> = emptyList()

        /** True when a passed or degraded runtime probe took part in step 3 as a provider. */
        private var runtimeWasCandidate = false

        val result: MergedAvailability

        init {
            val failed = runtime?.outcome as? ProbeOutcome.Failed
            when {
                runtime != null && failed != null -> decideOverAll(
                    DecisionSource.RUNTIME_PROBE,
                    runtime.probeId,
                    runtimeView(failed),
                    candidates,
                    profileClaim,
                )

                else -> {
                    val profileUsed = chooseProvider(candidates, runtime, profileClaim)
                    if (runtime != null && !runtimeWasCandidate) {
                        // A degraded probe that was not a provider, or an inconclusive probe, can
                        // only restrict the status.
                        val outcome = runtime.outcome
                        if (outcome is ProbeOutcome.Degraded || outcome is ProbeOutcome.Inconclusive) {
                            restrict(DecisionSource.RUNTIME_PROBE, runtime.probeId, runtimeView(outcome))
                        }
                    }
                    if (profileClaim != null && !profileUsed) {
                        restrict(DecisionSource.PROFILE, profileName, profileClaim)
                    }
                    applyInstallGate(install)
                }
            }
            result = MergedAvailability(current, providedBy, fallbacks, decidedBy)
        }

        /** A failed probe: [winner] decides, every other input is overridden. */
        private fun decideOverAll(
            source: DecisionSource,
            sourceId: String,
            winner: Availability,
            candidates: List<Candidate>,
            profileClaim: Availability?,
        ) {
            current = winner
            decidedBy = source
            step(source, sourceId, winner, StepOutcome.DECIDED)
            candidates.sortedWith(UNUSABLE_ORDER).forEach {
                step(it.source, it.sourceId, it.availability, StepOutcome.OVERRIDDEN)
            }
            profileClaim?.let { step(DecisionSource.PROFILE, profileName, it, StepOutcome.OVERRIDDEN) }
        }

        /** Step 3. Returns true when the profile declaration was used as the base status. */
        private fun chooseProvider(
            candidates: List<Candidate>,
            runtime: RuntimeProbe?,
            profileClaim: Availability?,
        ): Boolean {
            val all = ArrayList<Candidate>(candidates)
            if (runtime != null) {
                val outcome = runtime.outcome
                val anyUsableProvider = candidates.any { it.availability.status.isUsable() }
                // A passed probe is always a provider. A degraded probe is a provider only when no
                // plug-in can supply the capability; otherwise it restricts the plug-in result.
                if (outcome is ProbeOutcome.Passed || (outcome is ProbeOutcome.Degraded && !anyUsableProvider)) {
                    all += Candidate(DecisionSource.RUNTIME_PROBE, runtime.probeId, runtimeView(outcome))
                    runtimeWasCandidate = true
                }
            }
            val usable = all.filter { it.availability.status.isUsable() }.sortedWith(USABLE_ORDER)
            if (usable.isNotEmpty()) {
                val winner = usable.first()
                current = winner.availability
                decidedBy = winner.source
                providedBy = winner.sourceId
                fallbacks = usable.drop(1).map { it.sourceId }.filter { it != winner.sourceId }.distinct()
                step(winner.source, winner.sourceId, winner.availability, StepOutcome.DECIDED)
                usable.drop(1).forEach { step(it.source, it.sourceId, it.availability, StepOutcome.FALLBACK) }
                all.filter { !it.availability.status.isUsable() }.sortedWith(UNUSABLE_ORDER).forEach {
                    step(it.source, it.sourceId, it.availability, StepOutcome.OVERRIDDEN)
                }
                return false
            }
            if (all.isNotEmpty()) {
                val sorted = all.sortedWith(UNUSABLE_ORDER)
                val winner = sorted.first()
                current = winner.availability
                decidedBy = winner.source
                step(winner.source, winner.sourceId, winner.availability, StepOutcome.DECIDED)
                sorted.drop(1).forEach { step(it.source, it.sourceId, it.availability, StepOutcome.OVERRIDDEN) }
                return false
            }
            if (profileClaim != null) {
                // A declaration alone, with no provider, never reads better than unverified.
                current = if (profileClaim.status.restrictiveness() >= UNVERIFIED_RANK) {
                    profileClaim
                } else {
                    Availability(
                        AvailabilityStatus.UNVERIFIED,
                        CapabilityReasons.UNVERIFIED,
                        null,
                        AvailabilityConfidence.DECLARED,
                    )
                }
                decidedBy = DecisionSource.PROFILE
                step(DecisionSource.PROFILE, profileName, profileClaim, StepOutcome.DECIDED)
                return true
            }
            step(DecisionSource.CATALOG, null, current, StepOutcome.DECIDED)
            return false
        }

        private fun applyInstallGate(install: InstallState) {
            val level = install.level
            when {
                level == null -> restrict(
                    DecisionSource.INSTALL_LEVEL,
                    null,
                    Availability(
                        AvailabilityStatus.UNVERIFIED,
                        MergeReasons.INSTALL_LEVEL_UNKNOWN,
                        required,
                        AvailabilityConfidence.INFERRED,
                    ),
                )

                level < required -> restrict(DecisionSource.INSTALL_LEVEL, null, needsInstall(required))

                required == InstallLevel.L3 && !install.hookLoaded ->
                    restrict(DecisionSource.LSPOSED_HOOK, null, needsInstall(InstallLevel.L3))
            }
        }

        /** Replaces the status with [cap] only when [cap] is more restrictive. */
        private fun restrict(source: DecisionSource, sourceId: String?, cap: Availability) {
            if (cap.status.restrictiveness() > current.status.restrictiveness()) {
                current = cap
                decidedBy = source
                if (!cap.status.isUsable()) {
                    providedBy = null
                    fallbacks = emptyList()
                }
                step(source, sourceId, cap, StepOutcome.RESTRICTED)
            } else {
                step(source, sourceId, cap, StepOutcome.NO_EFFECT)
            }
        }

        private fun step(source: DecisionSource, sourceId: String?, availability: Availability, outcome: StepOutcome) {
            steps += DecisionStep(source, sourceId, availability.status, availability.reasonKey, outcome)
        }
    }

    private const val UNVERIFIED_RANK = 2

    /** Restrictiveness rank: a higher value is more restrictive. */
    private fun AvailabilityStatus.restrictiveness(): Int = when (this) {
        AvailabilityStatus.AVAILABLE -> 0
        AvailabilityStatus.DEGRADED -> 1
        AvailabilityStatus.UNVERIFIED -> UNVERIFIED_RANK
        AvailabilityStatus.NEEDS_PERMISSION -> 3
        AvailabilityStatus.NEEDS_INSTALL -> 4
        AvailabilityStatus.UNAVAILABLE -> 5
    }

    private fun AvailabilityConfidence.rank(): Int = when (this) {
        AvailabilityConfidence.PROBED -> 2
        AvailabilityConfidence.DECLARED -> 1
        AvailabilityConfidence.INFERRED -> 0
    }

    private val PROVIDER_ORDER: Comparator<ProviderInput> = compareBy<ProviderInput> { it.meta.id }
        .thenByDescending { it.meta.version }
        .thenBy { it.kind.ordinal }

    /** Best usable claim first: highest confidence, then least restrictive, then source kind, then name. */
    private val USABLE_ORDER: Comparator<Candidate> =
        compareByDescending<Candidate> { it.availability.confidence.rank() }
            .thenBy { it.availability.status.restrictiveness() }
            .thenBy { it.source.ordinal }
            .thenBy { it.sourceId }

    /** Deciding unusable claim first: highest confidence, then most restrictive, then source kind, then name. */
    private val UNUSABLE_ORDER: Comparator<Candidate> =
        compareByDescending<Candidate> { it.availability.confidence.rank() }
            .thenByDescending { it.availability.status.restrictiveness() }
            .thenBy { it.source.ordinal }
            .thenBy { it.sourceId }

    private fun catalogDefault(id: CapabilityId): Availability = unavailable(
        if (id.kind == CapabilityKind.FUTURE) CapabilityReasons.FUTURE_STANDARD else MergeReasons.NOT_PROVIDED,
        AvailabilityConfidence.INFERRED,
    )

    private fun unavailable(reason: String, confidence: AvailabilityConfidence): Availability =
        Availability(AvailabilityStatus.UNAVAILABLE, reason, null, confidence)

    private fun needsInstall(level: InstallLevel): Availability = Availability(
        AvailabilityStatus.NEEDS_INSTALL,
        CapabilityReasons.forMissingLevel(level),
        level,
        AvailabilityConfidence.INFERRED,
    )

    private fun declaredUnverified(): Availability = Availability(
        AvailabilityStatus.UNVERIFIED,
        CapabilityReasons.UNVERIFIED,
        null,
        AvailabilityConfidence.DECLARED,
    )

    /** How a runtime probe outcome reads as an availability, for steps and candidates. */
    private fun runtimeView(outcome: ProbeOutcome): Availability = when (outcome) {
        ProbeOutcome.Passed ->
            Availability(AvailabilityStatus.AVAILABLE, MergeReasons.AVAILABLE, null, AvailabilityConfidence.PROBED)

        is ProbeOutcome.Degraded -> Availability(
            AvailabilityStatus.DEGRADED,
            validOr(outcome.reasonKey, MergeReasons.DEGRADED),
            null,
            AvailabilityConfidence.PROBED,
        )

        is ProbeOutcome.Failed -> unavailable(
            validOr(outcome.reasonKey, MergeReasons.PROBE_FAILED),
            AvailabilityConfidence.PROBED,
        )

        is ProbeOutcome.Inconclusive -> Availability(
            AvailabilityStatus.UNVERIFIED,
            validOr(outcome.reasonKey, MergeReasons.PROBE_INCONCLUSIVE),
            null,
            AvailabilityConfidence.PROBED,
        )
    }

    /**
     * Fixes an input availability: an invalid reason key becomes the default key of its status, and a
     * "needs install" without a level gets the level that the capability needs.
     */
    private fun normalize(availability: Availability, id: CapabilityId): Availability {
        val level = if (availability.status == AvailabilityStatus.NEEDS_INSTALL && availability.requiredLevel == null) {
            CapabilityCatalog[id]?.minInstallLevel ?: VENDOR_CAPABILITY_LEVEL
        } else {
            availability.requiredLevel
        }
        val reason = validOr(availability.reasonKey, MergeReasons.defaultFor(availability.status, level))
        return if (level == availability.requiredLevel && reason == availability.reasonKey) {
            availability
        } else {
            availability.copy(reasonKey = reason, requiredLevel = level)
        }
    }

    private fun validOr(key: String, fallback: String): String = if (MergeReasons.isValid(key)) key else fallback

    private fun isValidName(name: String): Boolean =
        name.isNotBlank() && name.length <= MAX_NAME_LENGTH && name.none { it.isISOControl() }

    private fun boundedName(name: String): String = name.take(MAX_NAME_LENGTH)

    private fun Int.saturatingInc(): Int = if (this == Int.MAX_VALUE) this else this + 1
}
