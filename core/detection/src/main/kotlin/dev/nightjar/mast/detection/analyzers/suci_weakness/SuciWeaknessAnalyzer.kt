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
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryAnalyzer

/**
 * The SIM ID hiding weakness detector.
 *
 * Reason `suci_null_scheme` (information only, once per SIM load): the SuciProvisioning event of
 * this SIM shows the null scheme (scheme 0) or no home network key. That is "ID hiding: off". No
 * event means "ID hiding: unknown", which never gives this report. A trigger below medium
 * confidence gives no report. A SIM change starts a new SIM load, which can report again. A
 * device-wide event does not say which SIM it is about, so it never counts.
 *
 * The report of the SIM load is history ([HistoryAnalyzer]). It is saved apart from the checkpoint,
 * as the age of the report, and it comes back after a lane reset (a monitoring gap, a lost SIM
 * context), after the bridge connects again (it reads the SIM again) and after a restart of the
 * phone, so the same report does not come again after a gap. A report holds back a repeat for
 * [SuciWeaknessState.REPORT_WINDOW_NS] (24 hours) and a SIM change ends it at once.
 *
 * The move off 5G standalone (`sa_pushed_to_nsa`) is a check of the network type downgrade
 * detector now, so this analyzer reads no network type, signal or own-change events.
 */
class SuciWeaknessAnalyzer @Inject constructor() : Analyzer, HistoryAnalyzer {

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor = DESCRIPTOR

    override fun initialState(): ByteArray = SuciWeaknessState().encode()

    override val historyVersion: Int = HISTORY_VERSION

    override fun exportHistory(state: ByteArray): ByteArray? = historyOf(state)

    override fun importHistory(history: ByteArray): ByteArray? = historyOf(history)

    // The history is a state with the age of the report and no other memory, so one function reads
    // both. A state that does not parse, or that holds no report inside its window, gives null.
    private fun historyOf(bytes: ByteArray): ByteArray? =
        SuciWeaknessState.decode(bytes).historyOnly().takeIf { it.reportedNs != SuciWeaknessState.NONE }?.encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        if (event.suci_provisioning == null && event.sim_changed == null) return AnalyzerStep.unchanged(state)
        val at = event.ts_elapsed_ns
        // A state that is only history holds an age: the first event gives it a time.
        var s = SuciWeaknessState.decode(state).rebasedAt(at)
        // The elapsed clock went back: the old time of the report is not valid. Count the window
        // from now, so the report never repeats because of the jump.
        if (s.reportedNs != SuciWeaknessState.NONE && s.lastNs != SuciWeaknessState.NONE && at < s.lastNs) {
            s = s.copy(reportedNs = at)
        }
        val ownSim = event.sim == ctx.sim.index
        var finding: Finding? = null

        if (event.sim_changed != null && ownSim) s = s.copy(reportedNs = SuciWeaknessState.NONE)

        event.suci_provisioning?.takeIf { ownSim }?.let { suci ->
            if (hidingOff(suci) && !s.holdsBackAt(at) && rank(event.confidence) >= MIN_RANK) {
                finding = nullSchemeFinding(event, ctx)
                s = s.copy(reportedNs = at)
            }
        }

        return AnalyzerStep(s.copy(lastNs = at).encode(), listOfNotNull(finding))
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** No time work: only a SIM event can make a report. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun nullSchemeFinding(event: NormalizedEvent, ctx: SimContext): Finding = Finding(
        analyzerId = ID,
        analyzerVersion = VERSION,
        sim = ctx.sim,
        rawSeverity = RawSeverity.INFO,
        signalClass = SignalClass.WEAK,
        incidentType = IncidentType.SIM_ID_REQUESTED,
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
        const val VERSION: Int = 5

        /** The version of the history bytes. */
        const val HISTORY_VERSION: Int = 1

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
                whatToDo = listOf(StringRef("@string/suci_weakness_todo_1")),
            ),
            sources = emptyList(),
            changelog = listOf(
                ChangelogEntry(1, "2026-11-22", "First version."),
                ChangelogEntry(2, "2026-11-26", "Validation and shadow mode removed; detection logic unchanged."),
                ChangelogEntry(3, "2026-11-29", "The analyzer no longer keeps its own call window."),
                ChangelogEntry(4, "2026-11-30", "The move off 5G standalone (sa_pushed_to_nsa) moved to the network type downgrade detector. This analyzer keeps the null scheme report."),
                ChangelogEntry(VERSION, "2026-12-05", "The null scheme report is a row of the type SIM_ID_REQUESTED. It stays after a monitoring gap, after the bridge connects again and after a restart of the phone, so the same report does not come again; it holds back a repeat for 24 hours, and a SIM change ends it."),
            ),
            signals = listOf(
                SignalMapping(REASON_NULL, RawSeverity.INFO, SignalClass.WEAK, IncidentType.SIM_ID_REQUESTED),
            ),
            tiers = setOf(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5),
            optional = emptyList(),
            implementation = "kotlin:" + SuciWeaknessAnalyzer::class.java.name,
        )

        /** "ID hiding: off": the null scheme, or no home network key. */
        internal fun hidingOff(suci: SuciProvisioning): Boolean = suci.scheme_id == 0 || !suci.hn_key_present
    }
}
