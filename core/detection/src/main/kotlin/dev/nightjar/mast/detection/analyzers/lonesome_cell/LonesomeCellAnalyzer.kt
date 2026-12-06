package dev.nightjar.mast.detection.analyzers.lonesome_cell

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
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SystemInfoObserved
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryAnalyzer
import javax.inject.Inject
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.clusterKeyOf
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub

/**
 * The lonesome cell detector: the serving tower announces no nearby towers in its plain system
 * information, or its area code differs from every area code that its plain system information
 * lists for nearby towers. Both checks read decoded system information blocks only. The framework
 * cell list is not used: a phone may report no neighbours or stale ones there. The detector runs on
 * LTE and 2G serving cells only. A 5G serving cell never gives a finding: its neighbour information
 * is not in the blocks that this detector reads.
 *
 * Reasons:
 * - `area_code_differs`: the neighbour blocks of one cell (SIB4 and SIB5 on LTE, SI2, SI2bis and
 *   SI2ter on 2G) list area codes, and none of them is the area code of the cell. The area codes
 *   of the blocks of the last [SIB_WINDOW_NS] are joined, in the area code space of the network type
 *   of the cell (never mixed between types).
 * - `sib_no_neighbours`: the plain system information of the serving cell lists no neighbour in the
 *   blocks of its network type: an empty SIB4 and an empty SIB5 within [SIB_WINDOW_NS] on LTE, an
 *   empty SI2 on 2G. A block of the same cell that lists a neighbour (SIB4 or SIB5 on LTE, SI2,
 *   SI2bis or SI2ter on 2G) ends the check for that cell.
 *
 * Each reason is reported once per serving cell. Both checks remember at most
 * [LonesomeCellState.MAX_REPORTED] reported cells. The reported cells are history
 * ([HistoryAnalyzer]): they are saved apart from the checkpoint and come back after a lane reset (a
 * monitoring gap, a lost SIM context) and after a restart of the phone, so a cell that was
 * reported does not report again after a gap. The blocks and the times are machine state and start
 * again.
 *
 * No finding:
 * - While a change that NightJar made may hide neighbours: an enforcement event within
 *   [OWN_CHANGE_WINDOW_NS] or an open transaction (every check). A committed network-type lock
 *   ([NET_TYPE_LOCK_ACTIONS]) that is not reverted hides the area code check only on a 2G or 3G
 *   serving cell: NightJar locks remove only 2G and 3G, so a newer serving cell keeps its own-type
 *   neighbours. Other lasting changes hide nothing, and no lasting change hides the SIB check.
 * - While the own-change state is not known: in the first [OWN_CHANGE_WINDOW_NS] the analyzer runs.
 * - In the first [SETTLE_NS] after a break of the radio link (a loss of service, a radio or airplane
 *   mode change, a SIM change, a monitoring gap): the modem has not measured neighbours yet.
 * - A record below medium confidence, a device-wide record, or an unknown or reserved area code of
 *   the serving cell. Reserved area codes and sentinels in a neighbour list are left out.
 * - A block of a 5G cell or a block that does not belong to the network type of its cell.
 */
class LonesomeCellAnalyzer @Inject constructor() : Analyzer, HistoryAnalyzer {

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor = DESCRIPTOR

    override fun initialState(): ByteArray = LonesomeCellState().encode()

    override val historyVersion: Int = HISTORY_VERSION

    override fun exportHistory(state: ByteArray): ByteArray? = historyOf(state)

    override fun importHistory(history: ByteArray): ByteArray? = historyOf(history)

    // The history is a state with the reported cells and no machine state, so one function reads
    // both. A state that does not parse, or that holds no reported cell, gives null.
    private fun historyOf(bytes: ByteArray): ByteArray? {
        val history = LonesomeCellState.decode(bytes).historyOnly()
        return if (history.areaReported.isEmpty() && history.sibReported.isEmpty()) null else history.encode()
    }

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val before = LonesomeCellState.decode(state)
        val at = event.ts_elapsed_ns
        var s = before.copy(firstEventNs = if (before.firstEventNs == LonesomeCellState.NONE) at else before.firstEventNs)
        val findings = mutableListOf<Finding>()
        val ownSim = event.sim == ctx.sim.index

        event.enforcement_event?.let { s = onEnforcement(s, it, at) }

        // A loss of service, a radio or airplane mode change, a SIM change and a monitoring gap (a
        // modem restart, a bridge restart) break the radio link. The modem has measured no neighbours
        // yet, so the settle time starts. They can come for this SIM or for the whole device.
        val linkBroken = (ownSim && event.registration_state?.state in SERVICE_LOST) ||
            ((ownSim || event.sim == DEVICE_WIDE) &&
                (event.radio_power_changed != null || event.sim_changed != null || event.monitoring_gap != null))
        if (linkBroken) s = s.copy(resetAtNs = at)

        // Blocks older than the window are dropped first, so an old block never pairs with a new one.
        s = s.copy(sibs = s.sibs.filter { saturatingSub(at, it.atNs) <= SIB_WINDOW_NS })
        val sib = event.system_info_observed
        if (sib != null && ownSim) s = onSib(s, sib, event, ctx, findings)

        return AnalyzerStep(s.encode(), findings)
    }

    /** The analyzer has no timer: every check runs when a block arrives. */
    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun onEnforcement(s: LonesomeCellState, e: EnforcementEvent, at: Long): LonesomeCellState {
        if (e.phase == EnforcementEvent.Phase.PHASE_DRIFT) return s
        val txn = e.txn_id
        val open = when (e.phase) {
            EnforcementEvent.Phase.PHASE_BEGIN, EnforcementEvent.Phase.PHASE_APPLIED, EnforcementEvent.Phase.PHASE_VERIFIED ->
                AnalyzerSupport.addOpenTxn(s.openTxns, txn, LonesomeCellState.MAX_TXNS)
            EnforcementEvent.Phase.PHASE_UNSPECIFIED -> s.openTxns
            else -> s.openTxns - txn
        }
        // Only a network-type lock stays an explanation for as long as it holds. Any other lasting
        // change (for example a firewall or a privacy setting) hides no neighbour.
        val netTypeLock = e.action_id in NET_TYPE_LOCK_ACTIONS || e.feature_id in NET_TYPE_LOCK_ACTIONS
        val active = when (e.phase) {
            EnforcementEvent.Phase.PHASE_COMMITTED ->
                if (netTypeLock) AnalyzerSupport.addOpenTxn(s.activeChanges, txn, LonesomeCellState.MAX_TXNS) else s.activeChanges
            EnforcementEvent.Phase.PHASE_REVERTED, EnforcementEvent.Phase.PHASE_ABORTED, EnforcementEvent.Phase.PHASE_FAILED ->
                s.activeChanges - txn
            else -> s.activeChanges
        }
        return s.copy(lastOwnChangeNs = at, openTxns = open, activeChanges = active)
    }

    private fun onSib(
        state: LonesomeCellState,
        sib: SystemInfoObserved,
        event: NormalizedEvent,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): LonesomeCellState {
        val cell = sib.cell?.let(::cellIdOf) ?: return state
        val block = blockOf(cell.netType, sib.sib) ?: return state
        val at = event.ts_elapsed_ns
        val others = state.sibs.filterNot { it.block == block && it.cell == cell }
        val lists = sib.neighbour_count > 0 || sib.neighbour_tacs.isNotEmpty()
        val empty = !lists && sib.chain_complete != false
        // A block of unknown content (a broken chain) or of low confidence says nothing about the
        // neighbours: it only drops the older record of the same block.
        if (rank(event.confidence) < MIN_RANK || (!lists && !empty)) return state.copy(sibs = others)
        // The area codes that this block lists. The decoder gives them in the area code space of the
        // network type of the serving cell (LTE tracking areas, 2G location areas), so they compare
        // with the area code of the serving cell. Reserved values and sentinels are left out.
        val tacs = sib.neighbour_tacs
            .map { it.toLong() and UINT32_MASK }
            .filter { taggedTac(cell.netType, it, cell.mcc, cell.mnc) != null }
            .distinct()
            .take(LonesomeCellState.MAX_NEIGHBOURS)
        var s = state.copy(sibs = (others + SibSeen(block, cell, at, event.seq, empty, tacs)).takeLast(LonesomeCellState.MAX_SIBS))
        val mine = s.sibs.filter { it.cell == cell }

        // Area code check: every neighbour area code that the blocks of this cell list differs from
        // the area code of the cell. A neighbour set of one block is enough; the area codes of the
        // blocks of the last [SIB_WINDOW_NS] are joined. It keeps its own reported cells.
        val listed = mine.flatMap { it.tacs }.distinct()
        if (listed.isNotEmpty() && cell.tac !in listed &&
            taggedTac(cell.netType, cell.tac, cell.mcc, cell.mnc) != null &&
            cell !in s.areaReported && quiet(s, at, servingNetType = cell.netType)
        ) {
            val seqs = mine.filter { it.tacs.isNotEmpty() }.sortedBy { it.seq }.map { it.seq }
            findings += findingOf(REASON_AREA, seqs, cell, event, ctx)
            s = s.copy(areaReported = (s.areaReported + cell).takeLast(LonesomeCellState.MAX_REPORTED))
        }

        val required = REQUIRED_EMPTY_BLOCKS[cell.netType] ?: return s
        // The SIB check keeps its own reported cells, so SIB records of several cells do not repeat
        // the finding.
        // A network-type lock does not change what the cell broadcasts, so it never hides this check.
        if (mine.none { !it.empty } && required.all { need -> mine.any { it.block == need && it.empty } } &&
            cell !in s.sibReported && quiet(s, at, servingNetType = null)
        ) {
            val seqs = mine.sortedBy { it.seq }.map { it.seq }
            findings += findingOf(REASON_SIB, seqs, cell, event, ctx)
            s = s.copy(sibReported = (s.sibReported + cell).takeLast(LonesomeCellState.MAX_REPORTED))
        }
        return s
    }

    /**
     * True when nothing explains a missing neighbour list at [at]. A lasting network-type lock
     * explains it only when it can hide the neighbours of the serving cell: NightJar locks only ever
     * remove 2G and 3G, so they matter only for a 2G or 3G serving cell ([servingNetType]). A newer
     * serving cell keeps its own-type neighbours under such a lock. Null [servingNetType] means the
     * check does not read measured neighbours (the SIB check), so a lasting lock never hides it.
     */
    private fun quiet(s: LonesomeCellState, at: Long, servingNetType: Int?): Boolean {
        if (s.firstEventNs == LonesomeCellState.NONE || saturatingSub(at, s.firstEventNs) < OWN_CHANGE_WINDOW_NS) return false
        val last = s.lastOwnChangeNs
        // An applied change stays active until it is reverted. An open transaction whose end was
        // lost stops counting after the bound, so it never hides real findings for ever.
        // A modem that has just registered again has measured no neighbours yet.
        if (s.resetAtNs != LonesomeCellState.NONE && saturatingSub(at, s.resetAtNs) < SETTLE_NS) return false
        if (s.activeChanges.isNotEmpty() && servingNetType != null && servingNetType in LOCK_HIDDEN_TYPES) return false
        if (AnalyzerSupport.openTxnActive(s.openTxns, last, LonesomeCellState.NONE, at)) return false
        return last == LonesomeCellState.NONE || saturatingSub(at, last) > OWN_CHANGE_WINDOW_NS
    }

    private fun findingOf(reason: String, seqs: List<Long>, serving: CellId, event: NormalizedEvent, ctx: SimContext): Finding {
        val key = cellKeyOf(serving)
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.INFO,
            signalClass = SignalClass.WEAK,
            incidentType = IncidentType.UNTRUSTED_TOWER,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = "$PHENOMENON_PREFIX$reason",
            tags = listOf(TAG),
            clusterKey = clusterKeyOf(key) ?: Finding.NO_CLUSTER,
            evidenceSeqs = seqs.filter { it >= 0 }.distinct().ifEmpty { listOf(event.seq) },
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = if (rank(event.confidence) >= RANK_HIGH) Confidence.CONFIDENCE_HIGH else Confidence.CONFIDENCE_MEDIUM,
            cellKey = key,
            tsElapsedNs = event.ts_elapsed_ns,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
        )
    }

    companion object {
        private const val NANOS_PER_SECOND: Long = 1_000_000_000L

        /** The descriptor ID and the Hilt map key. */
        const val ID: String = "lonesome_cell"

        /** The descriptor version. */
        const val VERSION: Int = 8

        /** The version of the history bytes. */
        const val HISTORY_VERSION: Int = 2

        /**
         * The NightJar actions that lock the allowed network types: Block 2G, Block 3G, the network
         * hint policy and the 2G or 3G cell avoidance. All go through the network-type controller,
         * which only ever removes 2G and 3G.
         */
        val NET_TYPE_LOCK_ACTIONS: Set<String> = setOf("block_2g", "block_3g", "network_hint_policy", "avoid_suspect_cell")

        /** The serving network types whose neighbours a network-type lock can hide. */
        private val LOCK_HIDDEN_TYPES: Set<Int> = setOf(NetType.NET_TYPE_GSM.value, NetType.NET_TYPE_UMTS.value)

        const val REASON_AREA: String = "area_code_differs"
        const val REASON_SIB: String = "sib_no_neighbours"
        const val PHENOMENON_PREFIX: String = "tower.lonesome."
        const val TAG: String = "lonesome_cell"

        /** The neighbour blocks of one cell (SIB4 and SIB5 on LTE) must come within this time. */
        const val SIB_WINDOW_NS: Long = 10L * 60L * NANOS_PER_SECOND

        /** A change that NightJar made within this time can explain a missing neighbour list. */
        const val OWN_CHANGE_WINDOW_NS: Long = 120L * NANOS_PER_SECOND

        /** After a break of the radio link the modem has no neighbour list for this time: no finding. */
        const val SETTLE_NS: Long = 60L * NANOS_PER_SECOND

        private const val DEVICE_WIDE = -1

        private const val MIN_RANK = 2

        // Block codes of the neighbour list blocks. LTE lists neighbours in SIB4 (same frequency) and
        // SIB5 (other frequencies). 2G lists them in SI2, SI2bis and SI2ter.
        private const val BLOCK_SIB4 = 4
        private const val BLOCK_SIB5 = 5
        private const val BLOCK_SI2 = 2
        private const val BLOCK_SI2BIS = 22
        private const val BLOCK_SI2TER = 23

        /** The serving network types that the detector checks: LTE and 2G. Never 5G. */
        private val CHECKED_TYPES: Set<Int> = setOf(NetType.NET_TYPE_LTE.value, NetType.NET_TYPE_GSM.value)

        /** The blocks that must all be empty for the SIB check, for each checked network type. */
        private val REQUIRED_EMPTY_BLOCKS: Map<Int, Set<Int>> = mapOf(
            NetType.NET_TYPE_LTE.value to setOf(BLOCK_SIB4, BLOCK_SIB5),
            NetType.NET_TYPE_GSM.value to setOf(BLOCK_SI2),
        )

        /**
         * The block code of the block named [name] on a cell of network type [netType], or null when
         * the type is not checked or the block is not a neighbour list block of that type.
         */
        internal fun blockOf(netType: Int, name: String): Int? = when (netType) {
            NetType.NET_TYPE_LTE.value -> when (name.lowercase()) {
                "sib4" -> BLOCK_SIB4
                "sib5" -> BLOCK_SIB5
                else -> null
            }
            NetType.NET_TYPE_GSM.value -> when (name.lowercase()) {
                "si2" -> BLOCK_SI2
                "si2bis" -> BLOCK_SI2BIS
                "si2ter" -> BLOCK_SI2TER
                else -> null
            }
            else -> null
        }
        private const val RANK_HIGH = 3
        private const val UINT32_MASK = 0xFFFF_FFFFL
        private const val TAC_BITS = 32
        private const val PLMN_SHIFT = 40
        private const val FAMILY_LEGACY = 1L
        private const val FAMILY_LTE = 2L
        private const val FAMILY_NR = 3L

        // 0xFFFE (16-bit) and 0xFFFFFE (24-bit) are reserved: they mean "deleted" or "not valid".
        private const val MAX_16_BIT_TAC = 0xFFFDL
        private const val MAX_NR_TAC = 0xFFFFFDL

        private val SERVICE_LOST = setOf(
            RegistrationState.State.STATE_SEARCHING,
            RegistrationState.State.STATE_DENIED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_DEREGISTERED,
        )

        // The analyzer reads decoded system information only, so that capability is required; the
        // framework neighbour list is not read and is not named here.
        private val REQUIRES: Set<CapabilityId> = setOf(
            CapabilityId("obs.sib.content"),
            CapabilityId("ctx.enforcement.own_net_type_change"),
        )

        private val DESCRIPTOR: AnalyzerDescriptor = AnalyzerDescriptor(
            id = ID,
            version = VERSION,
            featureId = ID,
            kind = AnalyzerKind.CONSISTENCY,
            requires = CapabilityRequirement(all = REQUIRES),
            consumes = listOf(
                "SystemInfoObserved", "RegistrationState", "EnforcementEvent",
                "RadioPowerChanged", "SimChanged", "MonitoringGap",
            ),
            minConfidence = MinConfidence.MEDIUM,
            defaultEnabled = true,
            quietDuringEmergencyCall = true,
            severityOut = listOf(RawSeverity.INFO),
            gates = listOf(GateId.ATTACH_WINDOW),
            strings = AnalyzerStrings(
                title = StringRef("@string/lonesome_cell_title"),
                summary = StringRef("@string/lonesome_cell_summary"),
                innocentCauses = listOf(StringRef("@string/lonesome_cell_innocent_1"), StringRef("@string/lonesome_cell_innocent_2")),
                whatToDo = listOf(StringRef("@string/lonesome_cell_todo_1")),
            ),
            sources = emptyList(),
            changelog = listOf(
                ChangelogEntry(1, "2026-11-22", "First version."),
                ChangelogEntry(3, "2026-11-27", "No finding in the first minute after a break of the radio link; neighbours of another network are not compared."),
                ChangelogEntry(4, "2026-11-30", "Only a network-type lock on a 2G or 3G serving cell hides the neighbour checks, so Block 2G on a newer cell no longer silences the detector; the SIB check keeps its own reported cells."),
                ChangelogEntry(5, "2026-12-05", "The no neighbours reason is removed. The remaining checks run on LTE and 2G serving cells only, never on 5G. The SIB check uses the neighbour blocks of each network type (SIB4 and SIB5 on LTE, SI2 on 2G) and a cell with a listed neighbour is not reported. Reported cells are kept as a bounded list."),
                ChangelogEntry(6, "2026-12-05", "The reported cells stay after a lane reset and after a restart of the phone, so a reported cell does not report again after a gap. The reasons and the detection logic are unchanged."),
                ChangelogEntry(7, "2026-12-05", "The area code check reads the neighbour area codes of the decoded system information blocks, not the framework cell list. It is made per network type (LTE and 2G only)."),
                ChangelogEntry(VERSION, "2026-12-05", "The check needs decoded system information (obs.sib.content) and no longer asks for the framework neighbour list that it never reads. A phone without decoded system information shows the check as unavailable. The detection logic is unchanged."),
            ),
            signals = listOf(
                SignalMapping(REASON_AREA, RawSeverity.INFO, SignalClass.WEAK, IncidentType.UNTRUSTED_TOWER),
                SignalMapping(REASON_SIB, RawSeverity.INFO, SignalClass.WEAK, IncidentType.UNTRUSTED_TOWER),
            ),
            tiers = setOf(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5),
            implementation = "kotlin:" + LonesomeCellAnalyzer::class.java.name,
        )

        /** The identity of [key], or null when it has no known network type. */
        internal fun cellIdOf(key: CellKey): CellId? {
            if (key.net_type == NetType.NET_TYPE_UNSPECIFIED || key.net_type == NetType.NET_TYPE_NONE) return null
            return CellId(
                netType = key.net_type.value,
                mcc = key.mcc.take(3),
                mnc = key.mnc.take(3),
                tac = key.tac_or_lac.toLong() and UINT32_MASK,
                cellId = key.cell_id,
                pci = key.pci ?: -1,
                arfcn = key.arfcn ?: -1,
            )
        }

        /**
         * [tac] tagged with the family of [netType] in the bits above [TAC_BITS] and with the
         * network code of [mcc] and [mnc] in the bits above [PLMN_SHIFT] (0 when the network is not
         * known), or null when the area code is 0, a reserved value or a framework sentinel such as
         * `Integer.MAX_VALUE`.
         */
        internal fun taggedTac(netType: Int, tac: Long, mcc: String = "", mnc: String = ""): Long? {
            val family = when (netType) {
                NetType.NET_TYPE_GSM.value, NetType.NET_TYPE_UMTS.value -> FAMILY_LEGACY
                NetType.NET_TYPE_LTE.value -> FAMILY_LTE
                NetType.NET_TYPE_NR_NSA.value, NetType.NET_TYPE_NR_SA.value -> FAMILY_NR
                else -> return null
            }
            val max = if (family == FAMILY_NR) MAX_NR_TAC else MAX_16_BIT_TAC
            if (tac !in 1L..max) return null
            return (plmnCodeOf(mcc, mnc) shl PLMN_SHIFT) or (family shl TAC_BITS) or tac
        }

        /** The code of a valid network code (the country code and the network code), or 0 when it is not known. */
        internal fun plmnCodeOf(mcc: String, mnc: String): Long {
            val valid = mcc.length == 3 && mnc.length in 2..3 && (mcc + mnc).all { it in '0'..'9' }
            return if (valid) mcc.toLong() * 1000L + mnc.toLong() + 1L else 0L
        }

        private fun cellKeyOf(c: CellId): CellKey? {
            val type = NetType.fromValue(c.netType) ?: return null
            return CellKey(
                net_type = type,
                mcc = c.mcc,
                mnc = c.mnc,
                tac_or_lac = c.tac.toInt(),
                cell_id = c.cellId,
                pci = c.pci.takeIf { it >= 0 },
                arfcn = c.arfcn.takeIf { it >= 0 },
            )
        }
    }
}
