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
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SystemInfoObserved
import javax.inject.Inject
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.clusterKeyOf
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub

/**
 * The lonesome cell detector: the serving tower announces no nearby towers, or its area code
 * differs from the area code of every nearby tower that reports one.
 *
 * Reasons:
 * - `no_neighbours`: [EMPTY_POLLS] polls of the cell list in a row on the same registered serving
 *   cell with no neighbour. The descriptor requires a neighbour source, so an empty list means no
 *   neighbour. A loss of service ends the run.
 * - `area_code_differs`: one poll in which every neighbour that reports an area code has another
 *   area code than the serving cell.
 * - `sib_no_neighbours`: the plain system information of the serving cell has an empty SIB4 and
 *   an empty SIB5 within [SIB_WINDOW_NS].
 *
 * A poll is the cell records of this SIM within [POLL_WINDOW_NS] of the first one. It is checked
 * when any later event or a timer tick finds it complete. Each reason is reported once per
 * serving cell.
 *
 * No finding:
 * - While a change that NightJar made may hide neighbours: an enforcement event within
 *   [OWN_CHANGE_WINDOW_NS] or an open transaction (every check). A committed network-type lock
 *   ([NET_TYPE_LOCK_ACTIONS]) that is not reverted hides the two neighbour checks only on a 2G or 3G
 *   serving cell: NightJar locks remove only 2G and 3G, so a newer serving cell keeps its own-type
 *   neighbours. Other lasting changes hide nothing, and no lasting change hides the SIB check.
 * - Each reason is reported once per serving cell. The SIB check keeps its own reported cells.
 * - While the own-change state is not known: in the first [OWN_CHANGE_WINDOW_NS] the analyzer runs.
 * - In the first [SETTLE_NS] after a break of the radio link (a loss of service, a radio or airplane
 *   mode change, a SIM change, a monitoring gap): the modem has not measured neighbours yet.
 * - For the area code check, neighbours of another network are left out.
 * - A record below medium confidence, a device-wide record, or an unknown serving area code.
 */
class LonesomeCellAnalyzer @Inject constructor() : Analyzer {

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor = DESCRIPTOR

    override fun initialState(): ByteArray = LonesomeCellState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val before = LonesomeCellState.decode(state)
        val at = event.ts_elapsed_ns
        var s = before.copy(firstEventNs = if (before.firstEventNs == LonesomeCellState.NONE) at else before.firstEventNs)
        val findings = mutableListOf<Finding>()
        val ownSim = event.sim == ctx.sim.index

        // Any later event shows that the open poll is complete.
        val open = s.poll
        if (open != null && saturatingSub(at, open.startNs) > POLL_WINDOW_NS) s = close(s, ctx, findings)

        event.enforcement_event?.let { s = onEnforcement(s, it, at) }

        // A loss of service ends the run of empty polls: the next run starts again from zero.
        // A radio or airplane mode change, a SIM change and a monitoring gap (a modem restart, a
        // bridge restart) break the link in the same way. They can come for this SIM or for the
        // whole device.
        val linkBroken = (ownSim && event.registration_state?.state in SERVICE_LOST) ||
            ((ownSim || event.sim == DEVICE_WIDE) &&
                (event.radio_power_changed != null || event.sim_changed != null || event.monitoring_gap != null))
        if (linkBroken) s = s.copy(poll = null, emptyCell = null, emptySeqs = emptyList(), resetAtNs = at)

        val record = event.cell_observed
        if (record != null && ownSim) s = addRecord(s, record, event, at)

        val sib = event.system_info_observed
        if (sib != null && ownSim) s = onSib(s, sib, event, ctx, findings)

        s = s.copy(sibs = s.sibs.filter { saturatingSub(at, it.atNs) <= SIB_WINDOW_NS })
        return AnalyzerStep(s.encode(), findings)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        var s = LonesomeCellState.decode(state)
        val findings = mutableListOf<Finding>()
        val open = s.poll
        if (open != null && saturatingSub(nowNs, open.startNs) > POLL_WINDOW_NS) s = close(s, ctx, findings)
        s = s.copy(sibs = s.sibs.filter { saturatingSub(nowNs, it.atNs) <= SIB_WINDOW_NS })
        return AnalyzerStep(s.encode(), findings)
    }

    /**
     * A tick does work when the open poll is older than [POLL_WINDOW_NS]: it closes and can make a
     * finding. The test uses "older than", so the time is the end of the window plus one nanosecond.
     * The SIB list only drops old records at a tick, and every event drops them too, so it sets no
     * deadline.
     */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? {
        val s = LonesomeCellState.decode(state)
        return s.poll?.let { AnalyzerSupport.saturatingAdd(AnalyzerSupport.saturatingAdd(it.startNs, POLL_WINDOW_NS), 1L) }
    }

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

    private fun addRecord(s: LonesomeCellState, record: CellObserved, event: NormalizedEvent, at: Long): LonesomeCellState {
        val key = record.cell ?: return s
        val poll = s.poll ?: Poll(at, null, -1L, 0L, 0, emptyList(), emptyList(), 0, RANK_HIGH)
        val lowest = minOf(poll.lowestRank, rank(event.confidence))
        val next = if (record.serving) {
            val id = cellIdOf(key)
            if (record.registered && id != null) {
                poll.copy(
                    serving = id,
                    servingSeq = event.seq,
                    servingWallMs = event.ts_wall_ms,
                    reportedCount = record.neighbour_count.coerceAtLeast(0),
                    lowestRank = lowest,
                )
            } else {
                poll.copy(lowestRank = lowest)
            }
        } else {
            val tagged = taggedTac(key)
            poll.copy(
                neighbourSeqs = (poll.neighbourSeqs + event.seq).take(LonesomeCellState.MAX_NEIGHBOURS),
                neighbourTacs = if (tagged != null) (poll.neighbourTacs + tagged).take(LonesomeCellState.MAX_NEIGHBOURS) else poll.neighbourTacs,
                neighbourRecords = (poll.neighbourRecords + 1).coerceAtMost(Int.MAX_VALUE - 1),
                lowestRank = lowest,
            )
        }
        return s.copy(poll = next)
    }

    /** Checks the open poll and closes it. */
    private fun close(state: LonesomeCellState, ctx: SimContext, findings: MutableList<Finding>): LonesomeCellState {
        val poll = state.poll ?: return state
        var s = state.copy(poll = null)
        val serving = poll.serving ?: return s
        if (s.reportedCell != serving) s = s.copy(reported = emptySet(), reportedCell = serving)
        val neighbours = maxOf(poll.reportedCount, poll.neighbourRecords)
        if (neighbours > 0) {
            s = s.copy(emptyCell = null, emptySeqs = emptyList())
            // Only neighbours of the serving network type and network: other types and other
            // networks use other area code spaces. A neighbour with no known network counts.
            val servingTac = taggedTac(serving.netType, serving.tac)
            val servingPlmn = plmnCodeOf(serving.mcc, serving.mnc)
            val tacs = poll.neighbourTacs
                .filter { servingTac != null && sameSpace(it, servingTac, servingPlmn) }
                .map { it and PLAIN_TAC_MASK }
                .distinct()
            if (servingTac != null && tacs.isNotEmpty() && tacs.none { it == servingTac } &&
                REASON_AREA !in s.reported && quiet(s, poll.startNs, serving.netType) && poll.lowestRank >= MIN_RANK
            ) {
                findings += findingOf(REASON_AREA, listOf(poll.servingSeq) + poll.neighbourSeqs, poll, serving, ctx)
                s = s.copy(reported = s.reported + REASON_AREA)
            }
            return s
        }
        val run = if (s.emptyCell == serving) (s.emptySeqs + poll.servingSeq).takeLast(EMPTY_POLLS) else listOf(poll.servingSeq)
        s = s.copy(emptyCell = serving, emptySeqs = run)
        if (run.size >= EMPTY_POLLS && REASON_EMPTY !in s.reported &&
            quiet(s, poll.startNs, serving.netType) && poll.lowestRank >= MIN_RANK
        ) {
            findings += findingOf(REASON_EMPTY, run, poll, serving, ctx)
            s = s.copy(reported = s.reported + REASON_EMPTY)
        }
        return s
    }

    private fun onSib(
        state: LonesomeCellState,
        sib: SystemInfoObserved,
        event: NormalizedEvent,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): LonesomeCellState {
        val number = when (sib.sib.lowercase()) {
            "sib4" -> 4
            "sib5" -> 5
            else -> return state
        }
        val cell = sib.cell?.let(::cellIdOf) ?: return state
        val at = event.ts_elapsed_ns
        val others = state.sibs.filterNot { it.sib == number && it.cell == cell }
        val empty = sib.neighbour_count == 0 && sib.neighbour_tacs.isEmpty() && sib.chain_complete != false &&
            rank(event.confidence) >= MIN_RANK
        if (!empty) return state.copy(sibs = others)
        var s = state.copy(sibs = (others + EmptySib(number, cell, at, event.seq)).takeLast(LonesomeCellState.MAX_SIBS))
        val pair = s.sibs.filter { it.cell == cell }.map { it.sib }.toSet()
        // The SIB check keeps its own reported cells, so SIB records interleaved with cell polls of
        // another cell (or SIB records of several cells) do not repeat the finding.
        // A network-type lock does not change what the cell broadcasts, so it never hides this check.
        if (pair == setOf(4, 5) && cell !in s.sibReported && quiet(s, at, servingNetType = null)) {
            val seqs = s.sibs.filter { it.cell == cell }.sortedBy { it.seq }.map { it.seq }
            val poll = Poll(at, cell, event.seq, event.ts_wall_ms, 0, emptyList(), emptyList(), 0, rank(event.confidence))
            findings += findingOf(REASON_SIB, seqs, poll, cell, ctx)
            s = s.copy(sibReported = (s.sibReported + cell).takeLast(LonesomeCellState.MAX_SIBS))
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

    private fun findingOf(reason: String, seqs: List<Long>, poll: Poll, serving: CellId, ctx: SimContext): Finding {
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
            evidenceSeqs = seqs.filter { it >= 0 }.distinct().ifEmpty { listOf(poll.servingSeq) },
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = if (poll.lowestRank >= RANK_HIGH) Confidence.CONFIDENCE_HIGH else Confidence.CONFIDENCE_MEDIUM,
            cellKey = key,
            tsElapsedNs = poll.startNs,
            tsEpochMs = poll.servingWallMs.coerceAtLeast(0L),
        )
    }

    companion object {
        private const val NANOS_PER_SECOND: Long = 1_000_000_000L

        /** The descriptor ID and the Hilt map key. */
        const val ID: String = "lonesome_cell"

        /** The descriptor version. */
        const val VERSION: Int = 4

        /**
         * The NightJar actions that lock the allowed network types: Block 2G, Block 3G, the network
         * hint policy and the 2G or 3G cell avoidance. All go through the network-type controller,
         * which only ever removes 2G and 3G.
         */
        val NET_TYPE_LOCK_ACTIONS: Set<String> = setOf("block_2g", "block_3g", "network_hint_policy", "avoid_suspect_cell")

        /** The serving network types whose neighbours a network-type lock can hide. */
        private val LOCK_HIDDEN_TYPES: Set<Int> = setOf(NetType.NET_TYPE_GSM.value, NetType.NET_TYPE_UMTS.value)

        const val REASON_EMPTY: String = "no_neighbours"
        const val REASON_AREA: String = "area_code_differs"
        const val REASON_SIB: String = "sib_no_neighbours"
        const val PHENOMENON_PREFIX: String = "tower.lonesome."
        const val TAG: String = "lonesome_cell"

        /** Empty polls in a row that make a finding. */
        const val EMPTY_POLLS: Int = 3

        /** The records of one poll come within this time of the first record. */
        const val POLL_WINDOW_NS: Long = 2L * NANOS_PER_SECOND

        /** An empty SIB4 and an empty SIB5 of one cell must come within this time. */
        const val SIB_WINDOW_NS: Long = 10L * 60L * NANOS_PER_SECOND

        /** A change that NightJar made within this time can explain a missing neighbour list. */
        const val OWN_CHANGE_WINDOW_NS: Long = 120L * NANOS_PER_SECOND

        /** After a break of the radio link the modem has no neighbour list for this time: no finding. */
        const val SETTLE_NS: Long = 60L * NANOS_PER_SECOND

        private const val DEVICE_WIDE = -1

        private const val MIN_RANK = 2
        private const val RANK_HIGH = 3
        private const val UINT32_MASK = 0xFFFF_FFFFL
        private const val TAC_BITS = 32
        private const val PLMN_SHIFT = 40
        private const val FAMILY_MASK = 0xFFL
        private const val PLAIN_TAC_MASK = (1L shl PLMN_SHIFT) - 1L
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

        private val REQUIRES: Set<CapabilityId> = setOf(
            CapabilityId("obs.cell.neighbours"),
            CapabilityId("ctx.enforcement.own_net_type_change"),
        )

        private val DESCRIPTOR: AnalyzerDescriptor = AnalyzerDescriptor(
            id = ID,
            version = VERSION,
            featureId = ID,
            kind = AnalyzerKind.CONSISTENCY,
            requires = CapabilityRequirement(all = REQUIRES),
            consumes = listOf(
                "CellObserved", "SystemInfoObserved", "RegistrationState", "EnforcementEvent",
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
                ChangelogEntry(VERSION, "2026-11-30", "Only a network-type lock on a 2G or 3G serving cell hides the neighbour checks, so Block 2G on a newer cell no longer silences the detector; the SIB check keeps its own reported cells."),
            ),
            signals = listOf(
                SignalMapping(REASON_EMPTY, RawSeverity.INFO, SignalClass.WEAK, IncidentType.UNTRUSTED_TOWER),
                SignalMapping(REASON_AREA, RawSeverity.INFO, SignalClass.WEAK, IncidentType.UNTRUSTED_TOWER),
                SignalMapping(REASON_SIB, RawSeverity.INFO, SignalClass.WEAK, IncidentType.UNTRUSTED_TOWER),
            ),
            tiers = setOf(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5),
            optional = listOf(CapabilityId("obs.sib.content")),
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

        /** The area code of [key] tagged with its network type family, or null when it is not valid. */
        internal fun taggedTac(key: CellKey): Long? =
            taggedTac(key.net_type.value, key.tac_or_lac.toLong() and UINT32_MASK, key.mcc, key.mnc)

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

        /** True when the tagged area code [tagged] is in the same type family and network as the serving cell. */
        private fun sameSpace(tagged: Long, servingTac: Long, servingPlmn: Long): Boolean {
            val plmn = tagged ushr PLMN_SHIFT
            val sameFamily = ((tagged ushr TAC_BITS) and FAMILY_MASK) == ((servingTac ushr TAC_BITS) and FAMILY_MASK)
            return sameFamily && (plmn == 0L || servingPlmn == 0L || plmn == servingPlmn)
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
