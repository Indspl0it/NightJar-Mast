package dev.nightjar.mast.detection.analyzers.suci_weakness

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerStrings
import dev.nightjar.mast.core.api.analyzer.descriptor.ChangelogEntry
import dev.nightjar.mast.core.api.analyzer.descriptor.MinConfidence
import dev.nightjar.mast.core.api.analyzer.descriptor.SignalMapping
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SuciProvisioning
import javax.inject.Inject
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank

/**
 * The SIM ID hiding weakness detector.
 *
 * Reason `suci_null_scheme` (information only, once per SIM load): the SuciProvisioning event of
 * this SIM shows the null scheme (scheme 0) or no home network key. That is "ID hiding: off". No
 * event means "ID hiding: unknown", which never gives this report. A trigger below medium
 * confidence gives no report. A SIM change starts a new SIM load, which can report again. A
 * device-wide event does not say which SIM it is about, so it never counts.
 *
 * The move off 5G standalone (`sa_pushed_to_nsa`) is a check of the network type downgrade
 * detector now, so this analyzer reads no network type, signal or own-change events.
 */
class SuciWeaknessAnalyzer @Inject constructor() : Analyzer {

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor = DESCRIPTOR

    override fun initialState(): ByteArray = SuciWeaknessState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        var s = SuciWeaknessState.decode(state)
        val ownSim = event.sim == ctx.sim.index
        var finding: Finding? = null

        if (event.sim_changed != null && ownSim) s = s.copy(nullReported = false)

        event.suci_provisioning?.takeIf { ownSim }?.let { suci ->
            if (hidingOff(suci) && !s.nullReported && rank(event.confidence) >= MIN_RANK) {
                finding = nullSchemeFinding(event, ctx)
                s = s.copy(nullReported = true)
            }
        }

        return AnalyzerStep(s.encode(), listOfNotNull(finding))
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep =
        AnalyzerStep(SuciWeaknessState.decode(state).encode())

    /** No time work: only a SIM event can make a report. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun nullSchemeFinding(event: NormalizedEvent, ctx: SimContext): Finding = Finding(
        analyzerId = ID,
        analyzerVersion = VERSION,
        sim = ctx.sim,
        rawSeverity = RawSeverity.INFO,
        signalClass = SignalClass.WEAK,
        incidentType = IncidentType.INFO_ONLY,
        reason = REASON_NULL,
        signalKey = "$ID.$REASON_NULL",
        phenomenon = PHENOMENON_NULL,
        tags = listOf(TAG),
        clusterKey = Finding.NO_CLUSTER,
        evidenceSeqs = listOf(event.seq),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = if (rank(event.confidence) >= RANK_HIGH) Confidence.CONFIDENCE_HIGH else Confidence.CONFIDENCE_MEDIUM,
        cellKey = null,
        tsElapsedNs = event.ts_elapsed_ns,
        tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
    )

    companion object {
        /** The descriptor ID and the Hilt map key. */
        const val ID: String = "suci_weakness"

        /** The descriptor version. */
        const val VERSION: Int = 4

        const val REASON_NULL: String = "suci_null_scheme"
        const val PHENOMENON_NULL: String = "suci.null_scheme"

        /** The tag of the report. Not the downgrade tag. */
        const val TAG: String = "suci_weakness"

        private const val MIN_RANK = 2
        private const val RANK_HIGH = 3

        private val REQUIRES: Set<CapabilityId> = setOf(CapabilityId("obs.sim.suci_profile"))

        private val DESCRIPTOR: AnalyzerDescriptor = AnalyzerDescriptor(
            id = ID,
            version = VERSION,
            featureId = "network_downgrade",
            kind = AnalyzerKind.CONSISTENCY,
            requires = CapabilityRequirement(all = REQUIRES),
            consumes = listOf("SuciProvisioning", "SimChanged"),
            minConfidence = MinConfidence.MEDIUM,
            defaultEnabled = true,
            severityOut = listOf(RawSeverity.INFO),
            gates = emptyList(),
            strings = AnalyzerStrings(
                title = StringRef("@string/suci_weakness_title"),
                summary = StringRef("@string/suci_weakness_summary"),
                innocentCauses = listOf(StringRef("@string/suci_weakness_innocent_1"), StringRef("@string/suci_weakness_innocent_2")),
                whatToDo = listOf(StringRef("@string/suci_weakness_todo_1"), StringRef("@string/suci_weakness_todo_2")),
            ),
            sources = emptyList(),
            changelog = listOf(
                ChangelogEntry(1, "2026-11-22", "First version."),
                ChangelogEntry(2, "2026-11-26", "Validation and shadow mode removed; detection logic unchanged."),
                ChangelogEntry(3, "2026-11-29", "The analyzer no longer keeps its own call window."),
                ChangelogEntry(VERSION, "2026-11-30", "The move off 5G standalone (sa_pushed_to_nsa) moved to the network type downgrade detector. This analyzer keeps the null scheme report."),
            ),
            signals = listOf(
                SignalMapping(REASON_NULL, RawSeverity.INFO, SignalClass.WEAK, IncidentType.INFO_ONLY),
            ),
            tiers = setOf(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5),
            optional = emptyList(),
            implementation = "kotlin:" + SuciWeaknessAnalyzer::class.java.name,
        )

        /** "ID hiding: off": the null scheme, or no home network key. */
        internal fun hidingOff(suci: SuciProvisioning): Boolean = suci.scheme_id == 0 || !suci.hn_key_present
    }
}
