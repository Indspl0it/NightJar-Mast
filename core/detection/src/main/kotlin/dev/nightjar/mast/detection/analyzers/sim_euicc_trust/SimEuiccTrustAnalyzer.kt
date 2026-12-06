package dev.nightjar.mast.detection.analyzers.sim_euicc_trust

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimChanged
import javax.inject.Inject

/**
 * Checks the trust of the SIM in each slot: carrier privileges given with a public test key, a modem crash right after a SIM change, and eUICC test profiles.
 *
 * - [CarrierPrivilegeObserved]: `aosp_test_key` gives [REASON_TEST_KEY] (strong). A signer that
 *   is not a public test key gives nothing: the app has no list of operator signers, so an
 *   unknown signer is no evidence. One package gives the reason once per SIM: a new SIM in the
 *   slot clears the list.
 * - [SimChanged] (insert, new ICCID or IMSI, eSIM switch), then [ModemCrash] to the crashed state
 *   or with a coredump within [CRASH_WINDOW_NS], gives [REASON_CRASH] (strong) with both events as
 *   evidence. One SIM change gives it once.
 * - [SimChanged] for an eSIM profile of class test: an enabled or active profile gives
 *   [REASON_TEST_PROFILE_ENABLED] (strong), an added or disabled one gives
 *   [REASON_TEST_PROFILE_PRESENT] (medium). One profile gives each reason once.
 *
 * SIM events of a slot go to the lane of that slot. A device-wide carrier privilege event goes
 * only to the lane of the lowest SIM. A device-wide modem crash reaches every lane, and each lane
 * checks the SIM change of its own slot. The analyzer is not a device event reporter: every lane
 * gets the crash, so a SIM change on any slot followed by a crash is reported. A lane keeps only
 * the SIM change of its own slot, so one crash gives one finding for each SIM that changed, and
 * the finding names that SIM.
 */
class SimEuiccTrustAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy {
        AnalyzerDescriptorYaml.decode(SimEuiccTrustDescriptor.YAML)
    }

    override fun initialState(): ByteArray = SimEuiccTrustState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        if (rank(known(event.confidence)) < rank(MIN_CONFIDENCE)) return AnalyzerStep.unchanged(state)
        event.carrier_privilege_observed?.let { privilege ->
            if (!mineOrLowest(event, ctx)) return AnalyzerStep.unchanged(state)
            return onPrivilege(privilege, event, ctx, state)
        }
        event.sim_changed?.let { change ->
            if (event.sim != ctx.sim.index) return AnalyzerStep.unchanged(state)
            return onSimChanged(change, event, ctx, state)
        }
        event.modem_crash?.let { crash ->
            if (event.sim != ctx.sim.index && event.sim != DEVICE_SIM) return AnalyzerStep.unchanged(state)
            return onCrash(crash, event, ctx, state)
        }
        return AnalyzerStep.unchanged(state)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** No time-based work: only an event changes the state. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun onPrivilege(
        privilege: CarrierPrivilegeObserved,
        event: NormalizedEvent,
        ctx: SimContext,
        raw: ByteArray,
    ): AnalyzerStep {
        val pkg = privilege.package_.trim().take(MAX_NAME)
        if (pkg.isEmpty()) return AnalyzerStep.unchanged(raw)
        val reason = when {
            privilege.aosp_test_key -> REASON_TEST_KEY
            else -> return AnalyzerStep.unchanged(raw)
        }
        val current = SimEuiccTrustState.decode(raw)
        val key = "$reason|$pkg"
        if (key in current.reported) return AnalyzerStep.unchanged(raw)
        val tags = listOfNotNull(
            PACKAGE_TAG + pkg,
            RULE_TAG + privilege.rule_source.name.removePrefix("RULE_SOURCE_").lowercase(),
            PRIVILEGED_STATE_TAG.takeIf { privilege.read_privileged_phone_state },
        )
        val finding = finding(ctx, event, reason, listOf(event.seq), tags)
        return AnalyzerStep(current.report(key, MAX_REPORTED).encode(), listOf(finding))
    }

    private fun onSimChanged(
        change: SimChanged,
        event: NormalizedEvent,
        ctx: SimContext,
        raw: ByteArray,
    ): AnalyzerStep {
        var current = SimEuiccTrustState.decode(raw)
        val findings = ArrayList<Finding>()
        if (change.change in NEW_SIM) {
            val atNs = event.ts_elapsed_ns.coerceAtLeast(0L)
            // A new SIM or profile in the slot: its carrier privileges are checked again.
            current = current.copy(
                lastChangeSeq = event.seq,
                lastChangeNs = atNs,
                reported = current.reported.filterTo(LinkedHashSet()) { it.startsWith(PROFILE_KEY) },
            )
        }
        if (change.esim && change.profile_class == SimChanged.ProfileClass.PROFILE_CLASS_TEST) {
            val reason = when (change.change) {
                in ACTIVE_PROFILE -> REASON_TEST_PROFILE_ENABLED
                in PRESENT_PROFILE -> REASON_TEST_PROFILE_PRESENT
                else -> null
            }
            if (reason != null) {
                val profile = change.iccid_hash?.value_?.hex() ?: NO_PROFILE
                val key = "$PROFILE_KEY$reason|$profile"
                if (key !in current.reported) {
                    current = current.report(key, MAX_REPORTED)
                    val tags = listOf(CHANGE_TAG + change.change.name.removePrefix("CHANGE_").lowercase())
                    findings += finding(ctx, event, reason, listOf(event.seq), tags)
                }
            }
        }
        return AnalyzerStep(current.encode(), findings)
    }

    private fun onCrash(crash: ModemCrash, event: NormalizedEvent, ctx: SimContext, raw: ByteArray): AnalyzerStep {
        val crashed = crash.to_state == ModemCrash.ModemState.MODEM_STATE_CRASHED || crash.devcoredump
        if (!crashed) return AnalyzerStep.unchanged(raw)
        val current = SimEuiccTrustState.decode(raw)
        val changeSeq = current.lastChangeSeq ?: return AnalyzerStep.unchanged(raw)
        val changeNs = current.lastChangeNs ?: return AnalyzerStep.unchanged(raw)
        val atNs = event.ts_elapsed_ns.coerceAtLeast(0L)
        val next = current.copy(lastChangeSeq = null, lastChangeNs = null)
        if (atNs < changeNs) return AnalyzerStep(next.encode(), emptyList())
        if (atNs - changeNs > CRASH_WINDOW_NS) return AnalyzerStep(next.encode(), emptyList())
        val subsystem = crash.subsystem.trim().take(MAX_NAME)
        val tags = listOfNotNull(subsystem.takeIf { it.isNotEmpty() }?.let { SUBSYSTEM_TAG + it })
        val finding = finding(ctx, event, REASON_CRASH, listOf(changeSeq, event.seq), tags)
        return AnalyzerStep(next.encode(), listOf(finding))
    }

    /**
     * An event of this SIM, or a device-wide event in the lane of the lowest SIM. When the other
     * SIM is not known, this lane is the only one.
     */
    private fun mineOrLowest(event: NormalizedEvent, ctx: SimContext): Boolean = when (event.sim) {
        ctx.sim.index -> true
        DEVICE_SIM -> ctx.otherSim?.sim?.index?.let { it < 0 || it > ctx.sim.index } ?: true
        else -> false
    }

    private fun finding(
        ctx: SimContext,
        event: NormalizedEvent,
        reason: String,
        evidence: List<Long>,
        tags: List<String>,
    ): Finding {
        val strong = reason in STRONG_REASONS
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            // A device-wide carrier privilege event (SIM -1) is about the device, not about SIM 1.
            // A modem crash is device-wide too, but the reason is about the SIM that changed: the
            // finding keeps the SIM of its lane.
            sim = if (event.sim == DEVICE_SIM && reason != REASON_CRASH) SimSlot.DEVICE else ctx.sim,
            rawSeverity = if (strong) RawSeverity.HIGH else RawSeverity.LOW,
            signalClass = if (strong) SignalClass.STRONG else SignalClass.MEDIUM,
            incidentType = IncidentType.SIM_COMMAND,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = "$ID.$reason",
            tags = tags,
            clusterKey = Finding.NO_CLUSTER,
            evidenceSeqs = evidence,
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = known(event.confidence),
            cellKey = ctx.cellKey,
            tsElapsedNs = event.ts_elapsed_ns.coerceAtLeast(0L),
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
        )
    }

    private fun known(confidence: Confidence): Confidence =
        if (confidence == Confidence.CONFIDENCE_UNSPECIFIED) Confidence.CONFIDENCE_LOW else confidence

    companion object {
        const val ID: String = "sim_euicc_trust"
        const val VERSION: Int = 4
        const val REASON_TEST_KEY: String = "carrier_priv_test_key"
        const val REASON_CRASH: String = "sim_change_then_crash"
        const val REASON_TEST_PROFILE_ENABLED: String = "euicc_test_profile_enabled"
        const val REASON_TEST_PROFILE_PRESENT: String = "euicc_test_profile_present"

        const val PACKAGE_TAG: String = "package:"
        const val RULE_TAG: String = "rule_source:"
        const val PRIVILEGED_STATE_TAG: String = "read_privileged_phone_state"
        const val CHANGE_TAG: String = "change:"
        const val SUBSYSTEM_TAG: String = "subsystem:"

        /** A modem crash at most this long after a SIM change counts: 60 seconds. */
        const val CRASH_WINDOW_NS: Long = 60L * 1_000_000_000L

        /** The most reported keys that the state keeps. */
        const val MAX_REPORTED: Int = 64

        /** The longest package or subsystem name that the state and the tags keep. */
        const val MAX_NAME: Int = 253

        private const val DEVICE_SIM: Int = -1
        private const val PROFILE_KEY: String = "profile|"
        private const val NO_PROFILE: String = "unknown"
        private val MIN_CONFIDENCE = Confidence.CONFIDENCE_MEDIUM

        private val STRONG_REASONS = setOf(REASON_TEST_KEY, REASON_CRASH, REASON_TEST_PROFILE_ENABLED)

        /** Changes that put a new SIM or profile in use in the slot. */
        private val NEW_SIM = setOf(
            SimChanged.Change.CHANGE_INSERTED,
            SimChanged.Change.CHANGE_ICCID_CHANGED,
            SimChanged.Change.CHANGE_IMSI_CHANGED,
            SimChanged.Change.CHANGE_ESIM_PROFILE_ENABLED,
        )

        /** Changes after which the profile is the one in use. */
        private val ACTIVE_PROFILE = NEW_SIM

        /** Changes after which the profile is on the eUICC but not in use. */
        private val PRESENT_PROFILE = setOf(
            SimChanged.Change.CHANGE_ESIM_PROFILE_ADDED,
            SimChanged.Change.CHANGE_ESIM_PROFILE_DISABLED,
        )

        private val REQUIRES: Set<CapabilityId> = setOf(
            CapabilityId("obs.carrier.privileges"),
            CapabilityId("data.carrier_signers"),
        )
    }
}
