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
 * information. The check reads decoded system information blocks only. The framework cell list is
 * not used for neighbours: a phone may report no neighbours or stale ones there. The detector runs
 * on LTE and 2G serving cells only. A 5G serving cell never gives a finding: its neighbour
 * information is not in the blocks that this detector reads.
 *
 * Reason:
 * - `sib_no_neighbours`: the plain system information of the serving cell lists no neighbour in
 *   any block that is read. An empty SIB4 and an empty SIB5 within [SIB_WINDOW_NS] on LTE, an empty
 *   SI2 on 2G. A block of the same cell that lists a neighbour ends the check for that cell. The
 *   blocks that list neighbours of the same network type are SIB4 and SIB5 on LTE, SI2, SI2bis and
 *   SI2ter on 2G. The blocks that list neighbours of another network type count too: SIB6 (UTRA),
 *   SIB7 (GERAN) and SIB24 (NR) on LTE, SI2quater (UTRAN and E-UTRAN) on 2G. A tower that lists
 *   towers of another network type is not alone, so only a tower that lists none in any of them is
 *   reported.
 *
 * The serving cell:
 * - The check reports only the serving cell that the framework reports for the SIM (the SIM context
 *   cell key). The cell of the blocks must be that cell: the same network type, the same MCC and MNC
 *   as numbers, the same area code and the same cell identity. The physical cell ID and the channel
 *   are not compared. An unknown serving cell, or one with no MCC or MNC, gives no finding.
 * - A phone reads the system information of some neighbours too: the SIB1 of an LTE neighbour for
 *   a cell identity report, the SI3 of the strongest 2G neighbours for reselection. Those blocks
 *   carry the key of the neighbour, so they never count for the serving cell.
 * - The blocks come when the phone camps on a cell, and the framework reports the new serving cell
 *   some time later. So the check runs on every event of the SIM, also on the serving cell records
 *   (`CellObserved`), and reports as soon as both are known, within [SIB_WINDOW_NS] of the blocks.
 *
 * On 2G the log gives no channel, so the decoder cannot tell which SI3 is of the serving cell. The
 * SI2, SI2bis, SI2ter and SI2quater blocks have no cell of their own: a phone reads them only on its
 * serving cell, when it camps there. The check joins them to the serving cell when all of these hold:
 * - The SI3 of the serving cell came within [CAMP_READ_NS] of the last SI2 (the read at the camp),
 *   before or after it. Its flag says that it announces no SI2ter and no SI2quater. An SI3 of a
 *   neighbour, also between the SI2 and the SI3 of the serving cell, changes nothing.
 * - Since that SI2 the framework reported at most two serving cells, and the last one is the
 *   serving cell now: the cell at the time of the SI2, and the cell that the framework reported
 *   after it, with its usual delay. A third cell makes the owner of the SI2 unclear: no finding.
 * - The blocks of that camp read (within [CAMP_READ_NS] of the SI2) list no neighbour, and the SI2
 *   list is the complete BA list (its extension indication, or an SI2bis that completes it).
 *
 * The reason is reported once per serving cell. The check remembers at most
 * [LonesomeCellState.MAX_REPORTED] reported cells. The reported cells are history
 * ([HistoryAnalyzer]): they are saved apart from the checkpoint and come back after a lane reset (a
 * monitoring gap, a lost SIM context) and after a restart of the phone, so a cell that was
 * reported does not report again after a gap. The blocks and the times are machine state and start
 * again.
 *
 * No finding:
 * - While a change that NightJar made may hide neighbours: an enforcement event within
 *   [OWN_CHANGE_WINDOW_NS] or an open transaction. A network-type lock does not change what the
 *   tower broadcasts, so a lasting lock hides nothing.
 * - While the own-change state is not known: in the first [OWN_CHANGE_WINDOW_NS] the analyzer runs.
 * - In the first [SETTLE_NS] after a break of the radio link (a loss of service, a radio or airplane
 *   mode change, a SIM change, a monitoring gap): the modem has not measured neighbours yet.
 * - A record below medium confidence, a device-wide record, or an LTE record that gives no identity
 *   of its cell (no network code and no cell identity).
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
        return if (history.sibReported.isEmpty()) null else history.encode()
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
        s = s.copy(
            sibs = s.sibs.filter { saturatingSub(at, it.atNs) <= SIB_WINDOW_NS },
            si3s = s.si3s.filter { saturatingSub(at, it.atNs) <= SIB_WINDOW_NS },
        )
        // The context stage has applied this event before the analyzer runs, so the serving cell
        // of a serving cell record is already the new one.
        val serving = servingOf(ctx)
        s = s.copy(servingTrail = trailWith(s.servingTrail, serving))
        val sib = event.system_info_observed
        if (sib != null && ownSim) s = onSib(s, sib, event, serving)
        if (serving != null) s = check(s, serving, event, ctx, findings)

        return AnalyzerStep(s.encode(), findings)
    }

    /** The analyzer has no timer: every check runs when an event of the SIM arrives. */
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
        // A lasting change that NightJar made (a network-type lock, a firewall or a privacy setting)
        // does not change what the tower broadcasts, so only the time of the change and its open
        // transaction explain a missing neighbour list.
        return s.copy(lastOwnChangeNs = at, openTxns = open)
    }

    /** Stores one system information record of this SIM. It gives no finding by itself. */
    private fun onSib(state: LonesomeCellState, sib: SystemInfoObserved, event: NormalizedEvent, serving: CellId?): LonesomeCellState {
        val name = sib.sib.trim().lowercase()
        val key = sib.cell?.let(::cellIdOf)
        val at = event.ts_elapsed_ns
        val confident = rank(event.confidence) >= MIN_RANK
        val high = rank(event.confidence) >= RANK_HIGH
        if (name == SI3) {
            // The SI3 of the serving cell or of a neighbour. Only its identity and its flag count.
            val cell = key?.takeIf { it.netType == NetType.NET_TYPE_GSM.value && identified(it) } ?: return state
            val announcesMore = sib.chain_complete?.not() ?: return state
            if (!confident) return state
            val seen = Si3Seen(cell, at, event.seq, announcesMore, high)
            return state.copy(si3s = (state.si3s + seen).takeLast(LonesomeCellState.MAX_SI3S))
        }
        val gsmBlock = gsmBlockOf(name)
        if (gsmBlock != null && (key == null || key.netType == NetType.NET_TYPE_GSM.value)) {
            // A 2G neighbour list block. The phone reads it on its serving cell only, so it belongs to
            // the serving cell of this SIM. A cell in the record is not trusted.
            val others = state.sibs.filterNot { it.block == gsmBlock && it.cell == SERVING_2G }
            if (!confident) return state.copy(sibs = others)
            val lists = sib.neighbour_count > 0 || sib.neighbour_tacs.isNotEmpty()
            val seen = SibSeen(gsmBlock, SERVING_2G, at, event.seq, empty = !lists, complete = sib.chain_complete != false, high = high)
            val next = state.copy(sibs = (others + seen).takeLast(LonesomeCellState.MAX_SIBS))
            // A new SI2 is a new read at a camp: the trail starts again from the serving cell now.
            return if (gsmBlock == BLOCK_SI2) next.copy(servingTrail = listOfNotNull(serving)) else next
        }
        val cell = key ?: return state
        // A record with no network code and no cell identity is the priority record of a SIB6 or SIB7
        // that the decoder could not join to a SIB1. It names no cell.
        if (cell.mcc.isEmpty() && cell.cellId == 0L) return state
        if (cell.netType != NetType.NET_TYPE_LTE.value) return state
        val block = blockOf(cell.netType, name) ?: return state
        val others = state.sibs.filterNot { it.block == block && it.cell == cell }
        val lists = sib.neighbour_count > 0 || sib.neighbour_tacs.isNotEmpty()
        val empty = !lists && sib.chain_complete != false
        // A block of unknown content (a broken chain) or of low confidence says nothing about the
        // neighbours: it only drops the older record of the same block.
        if (!confident || (!lists && !empty)) return state.copy(sibs = others)
        val seen = SibSeen(block, cell, at, event.seq, empty, high = high)
        return state.copy(sibs = (others + seen).takeLast(LonesomeCellState.MAX_SIBS))
    }

    /** Reports [serving] when its blocks prove that it lists no neighbour and nothing explains it. */
    private fun check(
        s: LonesomeCellState,
        serving: CellId,
        event: NormalizedEvent,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): LonesomeCellState {
        // The check keeps its own reported cells, so records of several cells do not repeat the finding.
        if (s.sibReported.any { sameTower(it, serving) }) return s
        val proof = when (serving.netType) {
            NetType.NET_TYPE_LTE.value -> lteProof(s, serving)
            NetType.NET_TYPE_GSM.value -> gsmProof(s, serving)
            else -> null
        } ?: return s
        if (!quiet(s, event.ts_elapsed_ns)) return s
        findings += findingOf(REASON_SIB, proof, event, ctx)
        return s.copy(sibReported = (s.sibReported + serving).takeLast(LonesomeCellState.MAX_REPORTED))
    }

    /** The LTE blocks of [serving]: an empty SIB4 and an empty SIB5, and no block that lists a neighbour. */
    private fun lteProof(s: LonesomeCellState, serving: CellId): Proof? {
        val mine = s.sibs.filter { it.cell.netType == NetType.NET_TYPE_LTE.value && sameTower(it.cell, serving) }
        // A block of the cell that lists a neighbour of any network type ends the check.
        if (mine.isEmpty() || mine.any { !it.empty }) return null
        val required = REQUIRED_EMPTY_BLOCKS.getValue(NetType.NET_TYPE_LTE.value)
        if (!required.all { need -> mine.any { it.block == need } }) return null
        return Proof(mine.map { it.seq }, mine.all { it.high })
    }

    /** The 2G blocks of the last camp read, joined to [serving] (see the class text). */
    private fun gsmProof(s: LonesomeCellState, serving: CellId): Proof? {
        val blocks = s.sibs.filter { it.cell == SERVING_2G }
        val si2 = blocks.filter { it.block == BLOCK_SI2 }.maxByOrNull { it.atNs } ?: return null
        val read = blocks.filter { near(it.atNs, si2.atNs) }
        if (read.any { !it.empty }) return null
        // The SI2 list is the complete BA list, or an SI2bis of the same read completes it.
        if (!si2.complete && read.none { it.block == BLOCK_SI2BIS && it.complete }) return null
        val trail = s.servingTrail
        if (trail.isEmpty() || trail.size > 2 || !sameTower(trail.last(), serving)) return null
        val si3 = s.si3s
            .filter { sameTower(it.cell, serving) && near(it.atNs, si2.atNs) }
            .minByOrNull { distance(it.atNs, si2.atNs) } ?: return null
        if (si3.announcesMore) return null
        return Proof(read.map { it.seq } + si3.seq, read.all { it.high } && si3.high)
    }

    /**
     * True when nothing explains a missing neighbour list at [at]. The check reads the blocks that
     * the tower broadcasts, so a lasting change that NightJar made never hides it.
     */
    private fun quiet(s: LonesomeCellState, at: Long): Boolean {
        if (s.firstEventNs == LonesomeCellState.NONE || saturatingSub(at, s.firstEventNs) < OWN_CHANGE_WINDOW_NS) return false
        val last = s.lastOwnChangeNs
        // An open transaction whose end was lost stops counting after the bound, so it never hides
        // real findings for ever.
        // A modem that has just registered again has measured no neighbours yet.
        if (s.resetAtNs != LonesomeCellState.NONE && saturatingSub(at, s.resetAtNs) < SETTLE_NS) return false
        if (AnalyzerSupport.openTxnActive(s.openTxns, last, LonesomeCellState.NONE, at)) return false
        return last == LonesomeCellState.NONE || saturatingSub(at, last) > OWN_CHANGE_WINDOW_NS
    }

    private fun findingOf(reason: String, proof: Proof, event: NormalizedEvent, ctx: SimContext): Finding {
        // The finding names the serving cell that the framework reports, with its full key.
        val key = ctx.cellKey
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
            clusterKey = key?.let { clusterKeyOf(it) } ?: Finding.NO_CLUSTER,
            evidenceSeqs = proof.seqs.filter { it >= 0 }.distinct().sorted().ifEmpty { listOf(event.seq) },
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = if (proof.high) Confidence.CONFIDENCE_HIGH else Confidence.CONFIDENCE_MEDIUM,
            cellKey = key,
            tsElapsedNs = event.ts_elapsed_ns,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
        )
    }

    /** The evidence of a finding: the sequence numbers of the records and whether all were of high confidence. */
    private data class Proof(val seqs: List<Long>, val high: Boolean)

    companion object {
        private const val NANOS_PER_SECOND: Long = 1_000_000_000L

        /** The descriptor ID and the Hilt map key. */
        const val ID: String = "lonesome_cell"

        /** The descriptor version. */
        const val VERSION: Int = 10

        /**
         * The version of the history bytes. The history is the state with the reported cells only.
         * The states of the earlier layouts are still read, so the history of an earlier build stays
         * valid and the number does not change.
         */
        const val HISTORY_VERSION: Int = 2

        const val REASON_SIB: String = "sib_no_neighbours"
        const val PHENOMENON_PREFIX: String = "tower.lonesome."
        const val TAG: String = "lonesome_cell"

        /** The neighbour blocks of one cell (SIB4 and SIB5 on LTE) must come within this time. */
        const val SIB_WINDOW_NS: Long = 10L * 60L * NANOS_PER_SECOND

        /**
         * The 2G blocks of one camp read come within this time of the SI2, the SI3 of the serving
         * cell too. A full read of the BCCH takes a few seconds; an SI2quater in many parts takes
         * longer.
         */
        const val CAMP_READ_NS: Long = 30L * NANOS_PER_SECOND

        /** A change that NightJar made within this time can explain a missing neighbour list. */
        const val OWN_CHANGE_WINDOW_NS: Long = 120L * NANOS_PER_SECOND

        /** After a break of the radio link the modem has no neighbour list for this time: no finding. */
        const val SETTLE_NS: Long = 60L * NANOS_PER_SECOND

        private const val DEVICE_WIDE = -1

        private const val MIN_RANK = 2

        /** The name of the 2G type 3 record of the bridge. */
        private const val SI3 = "si3"

        // Block codes of the neighbour list blocks. LTE lists neighbours of its own type in SIB4
        // (same frequency) and SIB5 (other frequencies), and neighbours of other types in SIB6
        // (UTRA), SIB7 (GERAN) and SIB24 (NR). 2G lists neighbours of its own type in SI2, SI2bis
        // and SI2ter, and neighbours of other types in SI2quater (UTRAN and E-UTRAN).
        private const val BLOCK_SIB4 = 4
        private const val BLOCK_SIB5 = 5
        private const val BLOCK_SIB6 = 6
        private const val BLOCK_SIB7 = 7
        private const val BLOCK_SIB24 = 24
        private const val BLOCK_SI2 = 2
        private const val BLOCK_SI2BIS = 22
        private const val BLOCK_SI2TER = 23
        private const val BLOCK_SI2QUATER = 27

        /**
         * The cell of a 2G block of the serving cell. The block carries no trusted identity: the
         * identity is the serving cell that the framework reports.
         */
        internal val SERVING_2G: CellId = CellId(NetType.NET_TYPE_GSM.value, "", "", 0L, 0L, -1, -1)

        /**
         * The blocks that must all be empty for the SIB check on LTE. A block that lists a neighbour
         * of any kind (see [blockOf]) ends the check, so a tower that lists only towers of another
         * network type is not reported. The blocks of other network types list neighbours only: a
         * missing one proves nothing, so they are not in this set. On 2G the SI2 must be empty (see
         * the class text).
         */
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
                "sib6" -> BLOCK_SIB6
                "sib7" -> BLOCK_SIB7
                "sib24" -> BLOCK_SIB24
                else -> null
            }
            NetType.NET_TYPE_GSM.value -> gsmBlockOf(name)
            else -> null
        }

        /** The block code of the 2G neighbour list block named [name], or null. */
        private fun gsmBlockOf(name: String): Int? = when (name.lowercase()) {
            "si2" -> BLOCK_SI2
            "si2bis" -> BLOCK_SI2BIS
            "si2ter" -> BLOCK_SI2TER
            "si2quater" -> BLOCK_SI2QUATER
            else -> null
        }
        private const val RANK_HIGH = 3
        private const val UINT32_MASK = 0xFFFF_FFFFL

        private val SERVICE_LOST = setOf(
            RegistrationState.State.STATE_SEARCHING,
            RegistrationState.State.STATE_DENIED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_DEREGISTERED,
        )

        // The analyzer reads decoded system information only, so that capability is required; the
        // framework neighbour list is not read and is not named here. The serving cell records
        // (CellObserved) only start the check again when the framework reports the serving cell.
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
                "SystemInfoObserved", "CellObserved", "RegistrationState", "EnforcementEvent",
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
                ChangelogEntry(2, "2026-11-26", "Validation and shadow mode removed; detection logic unchanged."),
                ChangelogEntry(3, "2026-11-27", "No finding in the first minute after a break of the radio link; neighbours of another network are not compared."),
                ChangelogEntry(4, "2026-11-30", "Only a network-type lock on a 2G or 3G serving cell hides the neighbour checks, so Block 2G on a newer cell no longer silences the detector; the SIB check keeps its own reported cells."),
                ChangelogEntry(5, "2026-12-05", "The no neighbours reason is removed. The remaining checks run on LTE and 2G serving cells only, never on 5G. The SIB check uses the neighbour blocks of each network type (SIB4 and SIB5 on LTE, SI2 on 2G) and a cell with a listed neighbour is not reported. Reported cells are kept as a bounded list."),
                ChangelogEntry(6, "2026-12-05", "The reported cells stay after a lane reset and after a restart of the phone, so a reported cell does not report again after a gap. The reasons and the detection logic are unchanged."),
                ChangelogEntry(7, "2026-12-05", "The area code check reads the neighbour area codes of the decoded system information blocks, not the framework cell list. It is made per network type (LTE and 2G only)."),
                ChangelogEntry(8, "2026-12-05", "The check needs decoded system information (obs.sib.content) and no longer asks for the framework neighbour list that it never reads. A phone without decoded system information shows the check as unavailable. The detection logic is unchanged."),
                ChangelogEntry(9, "2026-12-12", "The area code reason is removed. A tower that lists neighbour towers of another network type (SIB6, SIB7 and SIB24 on LTE, SI2quater on 2G) is no longer reported as a tower with no neighbours. A lasting network-type lock hides nothing. The decoder now gives these blocks and the proof that a tower broadcasts no neighbour block."),
                ChangelogEntry(VERSION, "2026-12-12", "The check reports only the serving tower that Android reports, and the blocks must have the identity of that tower; the blocks of a neighbour tower never count. On 2G the SI2 blocks join the serving tower through the SI3 of that tower read at the same time, and the SI3 of a neighbour changes nothing. The check runs again when Android reports the serving tower after the blocks. An unknown serving tower gives no finding."),
            ),
            signals = listOf(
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

        /** The serving cell of the SIM context, or null when it is unknown or has no MCC and MNC. */
        internal fun servingOf(ctx: SimContext): CellId? = ctx.cellKey?.let(::cellIdOf)?.takeIf(::identified)

        /** True when [cell] has an MCC and an MNC that are numbers. */
        private fun identified(cell: CellId): Boolean = cell.mcc.toIntOrNull() != null && cell.mnc.toIntOrNull() != null

        /**
         * True when [a] and [b] are the same tower: the same network type, MCC and MNC as numbers, area
         * code and cell identity. The physical cell ID and the channel are not compared.
         */
        internal fun sameTower(a: CellId, b: CellId): Boolean {
            val mccA = a.mcc.toIntOrNull() ?: return false
            val mncA = a.mnc.toIntOrNull() ?: return false
            return a.netType == b.netType && mccA == b.mcc.toIntOrNull() && mncA == b.mnc.toIntOrNull() &&
                a.tac == b.tac && a.cellId == b.cellId
        }

        /** [trail] with [serving] added when it is new. A trail at its bound stays as it is. */
        private fun trailWith(trail: List<CellId>, serving: CellId?): List<CellId> = when {
            serving == null -> trail
            trail.isNotEmpty() && sameTower(trail.last(), serving) -> trail
            trail.size >= LonesomeCellState.MAX_TRAIL -> trail
            else -> trail + serving
        }

        private fun distance(a: Long, b: Long): Long = if (a >= b) saturatingSub(a, b) else saturatingSub(b, a)

        private fun near(a: Long, b: Long): Boolean = distance(a, b) <= CAMP_READ_NS
    }
}
