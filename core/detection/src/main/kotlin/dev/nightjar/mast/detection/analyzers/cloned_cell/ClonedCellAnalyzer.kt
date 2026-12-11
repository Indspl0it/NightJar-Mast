package dev.nightjar.mast.detection.analyzers.cloned_cell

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
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryAnalyzer
import javax.inject.Inject
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.clusterKeyOf
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingAdd
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub

/**
 * The cloned cell detector: one tower ID (the network code plus the LTE ECI or the NR NCI) seen on
 * a different channel number or physical cell ID within [CLONE_WINDOW_NS].
 *
 * - Every cell record of this SIM with a full tower ID counts, serving or neighbour.
 * - A record with a framework sentinel (for example `Integer.MAX_VALUE` or `Long.MAX_VALUE`), a
 *   value out of range, no cell ID (a 5G non-standalone secondary cell), no channel or no physical
 *   cell ID is ignored: an unknown value never makes a mismatch.
 * - Records below medium confidence never reach the analyzer (the descriptor `min_confidence`), and
 *   the analyzer checks that again before it emits, so unknown input never gives this finding.
 * - After a finding, the same tower ID gives no new finding within the clone window, so a tower that
 *   flips between two channels makes one finding per window.
 * - A device-wide record does not say which SIM saw it, so it is ignored.
 *
 * The finding has the class MEDIUM, never STRONG: a modem framework sometimes reports a stale cell
 * ID with a new physical cell ID, so one mismatch does not prove a copy. The raw severity stays HIGH
 * for the record.
 *
 * The map keeps at most [ClonedCellState.MAX_TOWERS] tower IDs and forgets a sighting after the
 * clone window.
 *
 * The "one finding per tower ID per clone window" rule is history ([HistoryAnalyzer]). It is saved
 * apart from the checkpoint, as the age of each finding, and it comes back after a lane reset
 * (a monitoring gap, a lost SIM context) and after a restart of the phone. The window then goes on
 * from where it stopped: the time of the gap is not counted. Sightings that gave no finding are
 * machine state. A lane reset drops them, so a sighting from before a gap never pairs with a
 * sighting from after it.
 */
class ClonedCellAnalyzer @Inject constructor() : Analyzer, HistoryAnalyzer {

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor = DESCRIPTOR

    override fun initialState(): ByteArray = ClonedCellState().encode()

    override val historyVersion: Int = HISTORY_VERSION

    override fun exportHistory(state: ByteArray): ByteArray? = historyOf(state)

    override fun importHistory(history: ByteArray): ByteArray? = historyOf(history)

    // The history is a state with the ages of the findings and no other memory, so one function
    // reads both. A state that does not parse, or that holds no finding in the clone window, gives null.
    private fun historyOf(bytes: ByteArray): ByteArray? =
        ClonedCellState.decode(bytes).historyOnly().takeIf { it.sightings.isNotEmpty() }?.encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val at = event.ts_elapsed_ns
        // A state that is only history holds ages: the first event gives them a time.
        val current = ClonedCellState.decode(state).rebasedAt(at)
        val record = event.cell_observed
        val key = record?.cell
        val sighting = if (event.sim == ctx.sim.index && key != null) sightingOf(key, at, event.seq) else null
        val kept = prune(current.sightings, at)
        if (sighting == null || rank(event.confidence) < MIN_RANK) {
            return AnalyzerStep(ClonedCellState(kept).encode())
        }
        val previous = kept.firstOrNull { it.sameTower(sighting) }
        val others = kept.filterNot { it.sameTower(sighting) }
        val clone = previous != null && (previous.arfcn != sighting.arfcn || previous.pci != sighting.pci)
        val reportable = clone &&
            (previous.reportedAtNs == ClonedCellState.NONE || saturatingSub(at, previous.reportedAtNs) > CLONE_WINDOW_NS)
        val stored = sighting.copy(reportedAtNs = if (reportable) at else previous?.reportedAtNs ?: ClonedCellState.NONE)
        val next = (others + stored).sortedBy { it.atNs }.takeLast(ClonedCellState.MAX_TOWERS)
        val finding = if (reportable) findingOf(previous, sighting, key, event, ctx) else null
        return AnalyzerStep(ClonedCellState(next).encode(), listOfNotNull(finding))
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val current = ClonedCellState.decode(state).rebasedAt(nowNs)
        return AnalyzerStep(ClonedCellState(prune(current.sightings, nowNs)).encode())
    }

    /**
     * No time work: a tick here would only drop old data, and every event already drops it. Nothing
     * can make a finding at a later time, so only an event wakes the lane.
     */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun findingOf(a: Sighting, b: Sighting, key: CellKey?, event: NormalizedEvent, ctx: SimContext): Finding = Finding(
        analyzerId = ID,
        analyzerVersion = VERSION,
        sim = ctx.sim,
        rawSeverity = RawSeverity.HIGH,
        signalClass = SignalClass.MEDIUM,
        incidentType = IncidentType.UNTRUSTED_TOWER,
        reason = REASON,
        signalKey = "$ID.$REASON",
        phenomenon = PHENOMENON,
        tags = listOf(TAG),
        clusterKey = clusterKeyOf(key) ?: Finding.NO_CLUSTER,
        // A sighting that came from history has no event number in this run.
        evidenceSeqs = listOf(a.seq, b.seq).filter { it >= 0L }.distinct(),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = event.confidence,
        cellKey = key,
        tsElapsedNs = event.ts_elapsed_ns,
        tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
    )

    companion object {
        /** The descriptor ID and the Hilt map key. */
        const val ID: String = "cloned_cell"

        /** The descriptor version. */
        const val VERSION: Int = 6

        /** The version of the history bytes. */
        const val HISTORY_VERSION: Int = 1

        const val REASON: String = "cloned_cell"
        const val PHENOMENON: String = "tower.cloned_id"
        const val TAG: String = "cloned_cell"

        /** Two sightings of one tower ID within this time must agree on channel and physical cell ID. */
        const val CLONE_WINDOW_NS: Long = 30L * 60L * 1_000_000_000L

        private const val MIN_RANK = 2
        private const val MAX_ECI: Long = (1L shl 28) - 1
        private const val MAX_NCI: Long = (1L shl 36) - 1
        private val LTE_PCI = 0..503
        private val NR_PCI = 0..1007
        private val LTE_EARFCN = 0..262_143
        private val NR_ARFCN = 0..3_279_165

        private val REQUIRES: Set<CapabilityId> = setOf(CapabilityId("obs.cell.serving"))

        private val DESCRIPTOR: AnalyzerDescriptor = AnalyzerDescriptor(
            id = ID,
            version = VERSION,
            featureId = ID,
            kind = AnalyzerKind.CONSISTENCY,
            requires = CapabilityRequirement(all = REQUIRES),
            consumes = listOf("CellObserved"),
            minConfidence = MinConfidence.MEDIUM,
            defaultEnabled = true,
            severityOut = listOf(RawSeverity.HIGH),
            gates = listOf(GateId.ATTACH_WINDOW, GateId.SECOND_SIM_WITNESS),
            strings = AnalyzerStrings(
                title = StringRef("@string/cloned_cell_title"),
                summary = StringRef("@string/cloned_cell_summary"),
                innocentCauses = listOf(StringRef("@string/cloned_cell_innocent_1")),
                whatToDo = listOf(StringRef("@string/cloned_cell_todo_1"), StringRef("@string/cloned_cell_todo_2")),
            ),
            sources = emptyList(),
            changelog = listOf(
                ChangelogEntry(4, "2026-12-05", "The signal class is MEDIUM instead of STRONG: a framework can report a stale cell ID with a new physical cell ID."),
                ChangelogEntry(5, "2026-12-05", "The one finding per tower ID per window rule stays after a lane reset and after a restart of the phone. The reasons and the detection logic are unchanged."),
                ChangelogEntry(VERSION, "2026-12-11", "A repeated null check is removed. Detection logic unchanged."),
            ),
            signals = listOf(SignalMapping(REASON, RawSeverity.HIGH, SignalClass.MEDIUM, IncidentType.UNTRUSTED_TOWER)),
            tiers = setOf(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5),
            implementation = "kotlin:" + ClonedCellAnalyzer::class.java.name,
        )

        /** The sighting of [key], or null when the record lacks a full, valid tower ID, channel or PCI. */
        internal fun sightingOf(key: CellKey, atNs: Long, seq: Long): Sighting? {
            val family = when (key.net_type) {
                NetType.NET_TYPE_LTE -> Sighting.FAMILY_LTE
                NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NR_SA -> Sighting.FAMILY_NR
                else -> return null
            }
            val lte = family == Sighting.FAMILY_LTE
            val cellId = key.cell_id
            if (cellId <= 0L || cellId > (if (lte) MAX_ECI else MAX_NCI)) return null
            val pci = key.pci ?: return null
            val arfcn = key.arfcn ?: return null
            if (pci !in (if (lte) LTE_PCI else NR_PCI)) return null
            if (arfcn !in (if (lte) LTE_EARFCN else NR_ARFCN)) return null
            if (!isCode(key.mcc, 3..3) || !isCode(key.mnc, 2..3)) return null
            val tac = key.tac_or_lac.toLong() and 0xFFFF_FFFFL
            return Sighting(family, key.mcc, key.mnc, cellId, arfcn, pci, tac, atNs, seq, ClonedCellState.NONE)
        }

        private fun isCode(value: String, lengths: IntRange): Boolean = value.length in lengths && value.all { it in '0'..'9' }

        internal fun prune(sightings: List<Sighting>, nowNs: Long): List<Sighting> =
            sightings.filter { saturatingSub(nowNs, it.atNs) <= CLONE_WINDOW_NS }
    }
}
