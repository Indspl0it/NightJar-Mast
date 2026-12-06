package dev.nightjar.mast.detection.analyzers.network_downgrade

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerStrings
import dev.nightjar.mast.core.api.analyzer.descriptor.ChangelogEntry
import dev.nightjar.mast.core.api.analyzer.descriptor.MinConfidence
import dev.nightjar.mast.core.api.analyzer.descriptor.SignalMapping
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.finding.ReasonStrings
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import javax.inject.Inject
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.clusterKeyOf
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub

/**
 * The network type downgrade detector. It has three checks, each with its own reasons.
 *
 * Signal check (`dropped_to_2g`, `dropped_to_3g`): the serving network type moves from LTE or NR
 * to GSM or UMTS while the minute before the move showed LTE or NR with good signal.
 * - `dropped_to_2g`: the move ends on GSM. Raw severity low, a medium signal.
 * - `dropped_to_3g`: the move ends on UMTS. Information only.
 *
 * Operator 2G check (`on_2g_not_learned`, `on_2g_partner_roaming`): each network type change of
 * this SIM to GSM, at a place where the phone did not learn that 2G is normal for the serving
 * network. It needs no signal history.
 * - `on_2g_not_learned`: the SIM is not roaming. Raw severity low, a medium signal.
 * - `on_2g_partner_roaming`: the SIM is roaming. Raw severity low, a medium signal.
 * - The learned 2G presence comes from the SIM context. The context reads an unknown presence as
 *   "not learned", so an unknown presence never removes a warning.
 * - Only a change with a known reason counts. An unspecified reason can be a change that the user
 *   made, so it gives no finding.
 * - The own-change state counts as known from the first event, as in the context record that
 *   the rule read before it moved here.
 * - The descriptor gives these reasons their own gates (roaming, 2G normal here, attach window),
 *   so the coverage hole and second SIM witness gates of the signal check never reach them.
 *
 * 5G standalone check (`sa_pushed_to_nsa`, moved here from the SIM ID hiding detector): the SIM is
 * registered on 5G standalone, its profile says it can use it, and it moves to 5G non-standalone or
 * LTE while every NR standalone RSRP sample of the [LOOK_BACK_NS] before the move is at
 * [SA_MIN_RSRP_DBM] or better. Raw severity low, a medium signal. On 5G standalone the SIM hides
 * its ID, so a push off it can expose the ID.
 * - No finding for a standalone capability that is false or not known, a loss of service, an
 *   unknown source or target type, no NR standalone RSRP history, a trigger below medium
 *   confidence, an own change, or an own-change state that is not known yet.
 * - A call: the descriptor makes this reason quiet during any call and during an emergency call.
 *   A voice call on a phone with no voice over 5G falls back from 5G standalone to LTE on purpose
 *   (EPS fallback). The runner reads the call context and leaves the finding out; the analyzer
 *   keeps no call state and no timer. A move after the call ends is judged as usual.
 * - A SIM change starts a new SIM load: the capability and the 5G standalone view start again.
 * - Its own gates: coverage hole (both SIMs leave with poor signal) and roaming. It has no
 *   downgrade tag, so the "2G is normal here" gate never applies to it.
 * - It keeps its own view of the serving type, so its rules for a loss of service stay as they
 *   were in the old detector.
 *
 * The descriptor makes the detector quiet during an emergency call, because emergency calls often
 * use 2G or 3G. The runner applies that; the analyzer reads no call state.
 *
 * No finding from either check:
 * - A change that NightJar or the user made: a network type change with the reason NightJar action
 *   or user policy, or an enforcement event for this SIM within [OWN_CHANGE_WINDOW_NS] before the
 *   move, or an enforcement transaction that is still open.
 * - A device-wide event: it does not say which SIM moved.
 *
 * No signal check finding also for:
 * - A loss of service: the reason no service, a move to no network type (airplane mode, a SIM
 *   change, a modem restart), or a move from an unknown network type (the SIM searched or had no
 *   service before). A loss of service clears the signal history, so a later move cannot use the
 *   good signal from before the loss. After a loss the start type comes only from a later report
 *   of this SIM, never from the "from" field of the next change event.
 * - Unknown inputs: no RSRP sample in the minute before the move, a sample below
 *   [MIN_RSRP_DBM], an own-change state that is not known yet (the analyzer has not watched for a
 *   full own-change window), or a trigger event below medium confidence.
 *
 * One move gives at most one signal check finding: the analyzer waits for LTE or NR again before it
 * checks the next move. Every finding of a move to GSM has the phenomenon `downgrade.to_geran`, so
 * the findings of the two checks and the unsecured redirect finding of the same move merge.
 */
class NetworkDowngradeAnalyzer @Inject constructor() : Analyzer {

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor = DESCRIPTOR

    override fun initialState(): ByteArray = NetworkDowngradeState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val before = NetworkDowngradeState.decode(state)
        val at = event.ts_elapsed_ns
        var next = before.copy(firstEventNs = if (before.firstEventNs == NetworkDowngradeState.NONE) at else before.firstEventNs)
        var finding: Finding? = null
        var onTwoG: Finding? = null
        var pushed: Finding? = null

        // A device-wide event does not say which SIM changed, so it never moves the network type
        // of this SIM. It still counts as an own change, which can only prevent a finding.
        val ownSim = event.sim == ctx.sim.index

        event.enforcement_event?.let { next = onEnforcement(next, it, at) }

        // A new SIM load: the 5G standalone view, the SIM capability and the roaming memory start again.
        if (event.sim_changed != null && ownSim) {
            next = next.copy(
                saCapable = NetworkDowngradeState.UNKNOWN,
                onStandalone = false,
                saLeft = false,
                saNetType = 0,
                saSamples = emptyList(),
                lastRoaming = NetworkDowngradeState.ROAMING_UNKNOWN,
            )
        }

        event.suci_provisioning?.takeIf { ownSim }?.let { suci ->
            // False is "not known", never "cannot use 5G standalone".
            next = next.copy(saCapable = if (suci.sa_capable) NetworkDowngradeState.CAPABLE else NetworkDowngradeState.UNKNOWN)
        }

        event.net_type_changed?.let { change ->
            val own = change.reason == NetTypeChanged.Reason.REASON_USER_POLICY ||
                change.reason == NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION
            if (own) next = next.copy(lastOwnChangeNs = at)
            if (!ownSim) return@let
            onTwoG = operatorFinding(next, change, event, ctx)
            val saTo = anyKnown(change.to_net_type)
            if (change.reason == NetTypeChanged.Reason.REASON_NO_SERVICE || saTo == null) {
                next = next.copy(saNetType = saTo ?: 0, onStandalone = false, saLeft = saTo != null && saTo != SA)
            } else {
                val saFrom = anyKnown(change.from_net_type) ?: next.saNetType.takeIf { it != 0 }
                val result = saMove(next, saFrom, saTo, event, ctx, own)
                next = result.first
                pushed = result.second
            }
            // After a real loss of service the "from" field of the change can still name the type
            // from before the loss, so it does not count then. Without a loss (for example the first
            // event after start) the field still gives the start type.
            val from = if (next.serviceLost) null else known(change.from_net_type) ?: next.netType.takeIf { it != 0 }
            val to = known(change.to_net_type)
            if (change.reason == NetTypeChanged.Reason.REASON_NO_SERVICE) {
                next = next.copy(
                    netType = to ?: 0,
                    downgraded = to != null && isLegacy(to),
                    samples = emptyList(),
                    serviceLost = to == null,
                )
            } else if (to != null) {
                val result = move(next, from, to, event, ctx, ownReason = own)
                next = result.first
                finding = result.second
            } else if (change.to_net_type == NetType.NET_TYPE_NONE) {
                // The radio has no network type: airplane mode, a SIM change or a modem restart.
                // The next move starts from an unknown type, like after a loss of service.
                next = next.copy(netType = 0, downgraded = false, samples = emptyList(), serviceLost = true)
            }
        }

        event.registration_state?.takeIf { ownSim }?.let { reg ->
            // The roaming memory: only a home or roaming registration says it. Other states keep it.
            when (reg.state) {
                RegistrationState.State.STATE_REGISTERED_HOME -> next = next.copy(lastRoaming = NetworkDowngradeState.ROAMING_HOME)
                RegistrationState.State.STATE_REGISTERED_ROAMING -> next = next.copy(lastRoaming = NetworkDowngradeState.ROAMING_AWAY)
                else -> Unit
            }
            next = when (reg.state) {
                in REGISTERED -> {
                    val to = known(reg.net_type)
                    if (to == null) {
                        next
                    } else {
                        val result = move(next, next.netType.takeIf { it != 0 }, to, event, ctx, ownReason = false)
                        if (finding == null) finding = result.second
                        result.first
                    }
                }
                // Searching, denied, limited, emergency only, no service or deregistered: a loss
                // of service. The next move starts from an unknown network type.
                in SERVICE_LOST -> next.copy(netType = 0, downgraded = false, samples = emptyList(), serviceLost = true)
                else -> next
            }
            when (reg.state) {
                in REGISTERED -> anyKnown(reg.net_type)?.let { to ->
                    val result = saMove(next, next.saNetType.takeIf { it != 0 }, to, event, ctx, ownReason = false)
                    next = result.first
                    if (pushed == null) pushed = result.second
                }
                in SA_SERVICE_LOST -> {
                    next = next.copy(saNetType = 0, onStandalone = false, saLeft = false, saSamples = emptyList())
                }
                else -> Unit
            }
            Unit
        }

        event.cell_observed?.takeIf { ownSim }?.let { cell ->
            val key = cell.cell
            if (cell.serving && key != null) {
                val type = known(key.net_type)
                val rsrp = cell.rsrp.takeIf { it in RSRP_RANGE }
                if (type != null && rsrp != null) {
                    next = next.copy(samples = addSample(next.samples, RsrpSample(at, event.seq, type, rsrp, event.confidence.value)))
                }
                if (type != null && cell.registered) {
                    val result = move(next, next.netType.takeIf { it != 0 }, type, event, ctx, ownReason = false)
                    if (finding == null) finding = result.second
                    next = result.first
                }
                val saType = anyKnown(key.net_type)
                if (saType == SA && rsrp != null) {
                    next = next.copy(saSamples = (next.saSamples + NrSample(at, event.seq, rsrp, AnalyzerSupport.rank(event.confidence))).takeLast(NetworkDowngradeState.MAX_SAMPLES))
                }
                if (saType != null && cell.registered) {
                    val result = saMove(next, next.saNetType.takeIf { it != 0 }, saType, event, ctx, ownReason = false)
                    next = result.first
                    if (pushed == null) pushed = result.second
                }
            }
        }

        next = next.copy(samples = prune(next.samples, at), saSamples = pruneSa(next.saSamples, at))
        return AnalyzerStep(next.encode(), listOfNotNull(finding, onTwoG, pushed))
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val current = NetworkDowngradeState.decode(state)
        val pruned = current.copy(samples = prune(current.samples, nowNs), saSamples = pruneSa(current.saSamples, nowNs))
        return AnalyzerStep(pruned.encode())
    }

    /**
     * No time work: a tick here would only drop old data, and every event already drops it. Nothing
     * can make a finding at a later time, so only an event wakes the lane.
     */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun onEnforcement(state: NetworkDowngradeState, enforcement: EnforcementEvent, at: Long): NetworkDowngradeState {
        // A drift report is not a change that NightJar made.
        if (enforcement.phase == EnforcementEvent.Phase.PHASE_DRIFT) return state
        val open = when (enforcement.phase) {
            EnforcementEvent.Phase.PHASE_BEGIN, EnforcementEvent.Phase.PHASE_APPLIED, EnforcementEvent.Phase.PHASE_VERIFIED ->
                AnalyzerSupport.addOpenTxn(state.openTxns, enforcement.txn_id, NetworkDowngradeState.MAX_OPEN_TXNS)
            EnforcementEvent.Phase.PHASE_UNSPECIFIED -> state.openTxns
            else -> state.openTxns - enforcement.txn_id
        }
        return state.copy(lastOwnChangeNs = at, openTxns = open)
    }

    /**
     * The operator 2G finding of [change], a network type change of this SIM, or null.
     *
     * Each change to GSM is checked on its own, with no signal history and whatever the event
     * confidence: a network type change is a context event, so the runtime always passes it. A
     * finding needs a known change reason that is not an own change, no own change in the window
     * before, and a place where 2G is not learned normal for the serving network.
     */
    private fun operatorFinding(state: NetworkDowngradeState, change: NetTypeChanged, event: NormalizedEvent, ctx: SimContext): Finding? {
        if (change.to_net_type != NetType.NET_TYPE_GSM) return null
        if (change.reason !in OPERATOR_REASONS) return null
        val at = event.ts_elapsed_ns
        if (ownChangeNear(state, at)) return null
        if (ctx.twoGPresence == TwoGPresence.TWO_G_NORMAL_HERE) return null
        // The context reads an unknown or stale roaming state as "home". The last registration of
        // this SIM covers that gap, so a traveller is not reported as on the home network.
        val roaming = ctx.roaming || state.lastRoaming == NetworkDowngradeState.ROAMING_AWAY
        val reason = if (roaming) REASON_PARTNER_ROAMING else REASON_NOT_LEARNED
        val cell = ctx.cellKey
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.LOW,
            signalClass = SignalClass.MEDIUM,
            incidentType = IncidentType.FORCED_2G,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = PHENOMENON_GERAN,
            tags = listOf(TAG_DOWNGRADE),
            clusterKey = clusterKeyOf(cell) ?: Finding.NO_CLUSTER,
            evidenceSeqs = listOf(event.seq),
            gatesEvaluated = emptyList(),
            rateBased = false,
            // One piece of evidence: the finding is as sure as the change. Unknown counts as low.
            confidence = if (event.confidence == Confidence.CONFIDENCE_UNSPECIFIED) Confidence.CONFIDENCE_LOW else event.confidence,
            cellKey = cell,
            tsElapsedNs = at,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
        )
    }

    /**
     * Records a serving network type of [to] and checks the move from [from]. Returns the new
     * state and the finding, if any.
     */
    private fun move(
        state: NetworkDowngradeState,
        from: Int?,
        to: Int,
        event: NormalizedEvent,
        ctx: SimContext,
        ownReason: Boolean,
    ): Pair<NetworkDowngradeState, Finding?> {
        // A known type ends a loss of service.
        val next = state.copy(netType = to, downgraded = if (isLegacy(to)) state.downgraded else false, serviceLost = false)
        if (!isLegacy(to) || from == null || !isModern(from) || state.downgraded) return next to null
        // The move is checked now, whatever the result, so a second source does not check it again.
        val checked = next.copy(downgraded = true)
        if (ownReason) return checked to null
        return checked to findingFor(checked, to, event, ctx)
    }

    private fun findingFor(state: NetworkDowngradeState, to: Int, event: NormalizedEvent, ctx: SimContext): Finding? {
        val at = event.ts_elapsed_ns
        if (rank(event.confidence.value) < MIN_FINDING_RANK) return null
        if (!ownChangeKnown(state, at) || ownChangeNear(state, at)) return null
        val window = state.samples.filter { it.atNs in (at - LOOK_BACK_NS) until at && isModern(it.netType) }
        if (window.isEmpty() || window.any { it.rsrp < MIN_RSRP_DBM }) return null
        val reason = if (to == NetType.NET_TYPE_GSM.value) REASON_2G else REASON_3G
        val severity = if (reason == REASON_2G) RawSeverity.LOW else RawSeverity.INFO
        val last = window.last()
        val cell = event.cell_observed?.cell?.takeIf { event.cell_observed?.serving == true } ?: ctx.cellKey
        val confidence = lowest(event.confidence.value, window.minOf { rank(it.confidence) })
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = severity,
            signalClass = if (reason == REASON_2G) SignalClass.MEDIUM else SignalClass.WEAK,
            incidentType = if (reason == REASON_2G) IncidentType.FORCED_2G else IncidentType.NETWORK_DOWNGRADED,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = if (to == NetType.NET_TYPE_GSM.value) PHENOMENON_GERAN else PHENOMENON_UTRAN,
            tags = listOf(TAG_DOWNGRADE),
            clusterKey = clusterKeyOf(cell) ?: Finding.NO_CLUSTER,
            evidenceSeqs = listOf(last.seq, event.seq).distinct(),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = confidence,
            cellKey = cell,
            tsElapsedNs = at,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
        )
    }

    /**
     * Records a serving network type of [to] in the 5G standalone view and checks a move off 5G
     * standalone from [from]. Returns the new state and the finding, if any.
     */
    private fun saMove(
        state: NetworkDowngradeState,
        from: Int?,
        to: Int,
        event: NormalizedEvent,
        ctx: SimContext,
        ownReason: Boolean,
    ): Pair<NetworkDowngradeState, Finding?> {
        if (to == SA) return state.copy(saNetType = to, onStandalone = true, saLeft = false) to null
        val next = state.copy(saNetType = to, onStandalone = false)
        val pushedOff = from == SA && state.onStandalone && !state.saLeft && (to == NSA || to == LTE)
        if (!pushedOff) return next.copy(saLeft = next.saLeft || from == SA) to null
        // The move is checked now, whatever the result, so a second source does not check it again.
        val checked = next.copy(saLeft = true)
        if (ownReason) return checked to null
        return checked to saFindingFor(checked, event, ctx)
    }

    private fun saFindingFor(state: NetworkDowngradeState, event: NormalizedEvent, ctx: SimContext): Finding? {
        val at = event.ts_elapsed_ns
        val eventRank = AnalyzerSupport.rank(event.confidence)
        if (eventRank < MIN_FINDING_RANK) return null
        if (state.saCapable != NetworkDowngradeState.CAPABLE) return null
        if (!ownChangeKnown(state, at) || ownChangeNear(state, at)) return null
        val window = state.saSamples.filter { it.atNs in (at - LOOK_BACK_NS) until at }
        if (window.isEmpty() || window.any { it.rsrp < SA_MIN_RSRP_DBM }) return null
        val cell = event.cell_observed?.cell?.takeIf { event.cell_observed?.serving == true } ?: ctx.cellKey
        val lowest = minOf(eventRank, window.minOf { it.rank })
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.LOW,
            signalClass = SignalClass.MEDIUM,
            incidentType = IncidentType.SIM_ID_REQUESTED,
            reason = REASON_SA_PUSHED,
            signalKey = "$ID.$REASON_SA_PUSHED",
            phenomenon = PHENOMENON_SA_PUSHED,
            tags = listOf(TAG_SA_PUSH),
            clusterKey = clusterKeyOf(cell) ?: Finding.NO_CLUSTER,
            evidenceSeqs = listOf(window.last().seq, event.seq).distinct(),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = if (lowest >= RANK_HIGH) Confidence.CONFIDENCE_HIGH else Confidence.CONFIDENCE_MEDIUM,
            cellKey = cell,
            tsElapsedNs = at,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
        )
    }

    private fun ownChangeKnown(state: NetworkDowngradeState, at: Long): Boolean =
        state.firstEventNs != NetworkDowngradeState.NONE && saturatingSub(at, state.firstEventNs) >= OWN_CHANGE_WINDOW_NS

    private fun ownChangeNear(state: NetworkDowngradeState, at: Long): Boolean {
        val last = state.lastOwnChangeNs
        if (AnalyzerSupport.openTxnActive(state.openTxns, last, NetworkDowngradeState.NONE, at)) return true
        return last != NetworkDowngradeState.NONE && saturatingSub(at, last) <= OWN_CHANGE_WINDOW_NS
    }

    companion object {
        private const val NANOS_PER_SECOND: Long = 1_000_000_000L

        /** The descriptor ID and the Hilt map key. */
        const val ID: String = "network_downgrade"

        /** The descriptor version. */
        const val VERSION: Int = 5

        const val REASON_2G: String = "dropped_to_2g"
        const val REASON_3G: String = "dropped_to_3g"

        /** A move to GSM where 2G is not learned normal, on the home network or another network. */
        const val REASON_NOT_LEARNED: String = "on_2g_not_learned"

        /** A move to a partner GSM cell while roaming, where 2G is not learned normal. */
        const val REASON_PARTNER_ROAMING: String = "on_2g_partner_roaming"

        /** A move off 5G standalone with good NR signal. The reason key of the old SIM ID detector. */
        const val REASON_SA_PUSHED: String = "sa_pushed_to_nsa"

        /** The phenomenon of a move off 5G standalone, as the SIM ID detector named it. */
        const val PHENOMENON_SA_PUSHED: String = "suci.sa_pushed_to_nsa"

        /**
         * The tag of a move off 5G standalone, as the SIM ID detector named it. Not the downgrade tag:
         * the "2G is normal here" gate must not apply to this finding.
         */
        const val TAG_SA_PUSH: String = "suci_weakness"

        /** The phenomenon of a move to GSM, shared with the unsecured redirect finding. */
        const val PHENOMENON_GERAN: String = "downgrade.to_geran"
        const val PHENOMENON_UTRAN: String = "downgrade.to_utran"
        const val TAG_DOWNGRADE: String = "downgrade"

        /** The look-back before a move. */
        const val LOOK_BACK_NS: Long = 60L * NANOS_PER_SECOND

        /** A change that NightJar or the user made within this time before a move explains it. */
        const val OWN_CHANGE_WINDOW_NS: Long = 120L * NANOS_PER_SECOND

        /** The lowest RSRP in the look-back that still counts as good LTE or NR signal. */
        const val MIN_RSRP_DBM: Int = -110

        /** Every NR standalone sample of the look-back must be at this RSRP or better. */
        const val SA_MIN_RSRP_DBM: Int = -105

        private val RSRP_RANGE = -156..-31
        private const val MIN_FINDING_RANK = 2
        private const val RANK_HIGH = 3
        private val SA = NetType.NET_TYPE_NR_SA.value
        private val NSA = NetType.NET_TYPE_NR_NSA.value
        private val LTE = NetType.NET_TYPE_LTE.value

        // The loss-of-service states of the 5G standalone view, as the SIM ID detector had them.
        private val SA_SERVICE_LOST = setOf(
            RegistrationState.State.STATE_SEARCHING,
            RegistrationState.State.STATE_DENIED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_DEREGISTERED,
        )

        /**
         * The change reasons that the operator 2G check reads: every known reason that is not an
         * own change. An unspecified reason is unknown, so it never counts.
         */
        private val OPERATOR_REASONS = setOf(
            NetTypeChanged.Reason.REASON_REDIRECT,
            NetTypeChanged.Reason.REASON_RESELECTION,
            NetTypeChanged.Reason.REASON_HANDOVER,
            NetTypeChanged.Reason.REASON_NO_SERVICE,
        )

        // An unknown registration state with a known network type still names the serving type.
        private val REGISTERED = setOf(
            RegistrationState.State.STATE_UNSPECIFIED,
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
            RegistrationState.State.STATE_CONNECTED,
            RegistrationState.State.STATE_IDLE,
        )
        private val SERVICE_LOST = setOf(
            RegistrationState.State.STATE_SEARCHING,
            RegistrationState.State.STATE_DENIED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_DEREGISTERED,
            RegistrationState.State.STATE_DISCONNECTED,
        )

        private val REQUIRES: Set<CapabilityId> = setOf(
            CapabilityId("obs.net_type.current"),
            CapabilityId("ctx.enforcement.own_net_type_change"),
        )

        /** The gates of the operator 2G reasons. The signal check uses the descriptor-wide list. */
        private val OPERATOR_GATES = listOf(GateId.ROAMING_FOREIGN_PLMN, GateId.TWO_G_NORMAL_HERE, GateId.ATTACH_WINDOW)

        private val DESCRIPTOR: AnalyzerDescriptor = AnalyzerDescriptor(
            id = ID,
            version = VERSION,
            featureId = ID,
            kind = AnalyzerKind.CONSISTENCY,
            requires = CapabilityRequirement(all = REQUIRES),
            consumes = listOf(
                "NetTypeChanged",
                "RegistrationState",
                "CellObserved",
                "RrcEventObserved",
                "EnforcementEvent",
                "SuciProvisioning",
                "SimChanged",
            ),
            minConfidence = MinConfidence.MEDIUM,
            defaultEnabled = true,
            quietDuringEmergencyCall = true,
            severityOut = listOf(RawSeverity.LOW, RawSeverity.INFO),
            gates = listOf(
                GateId.ATTACH_WINDOW,
                GateId.ROAMING_FOREIGN_PLMN,
                GateId.TWO_G_NORMAL_HERE,
                GateId.COVERAGE_HOLE,
                GateId.SECOND_SIM_WITNESS,
            ),
            strings = AnalyzerStrings(
                title = StringRef("@string/network_downgrade_title"),
                summary = StringRef("@string/network_downgrade_summary"),
                innocentCauses = listOf(
                    StringRef("@string/network_downgrade_innocent_1"),
                    StringRef("@string/network_downgrade_innocent_2"),
                    StringRef("@string/network_downgrade_innocent_roaming"),
                    StringRef("@string/network_downgrade_innocent_sa_gaps"),
                ),
                whatToDo = listOf(
                    StringRef("@string/network_downgrade_todo_1"),
                    StringRef("@string/network_downgrade_todo_2"),
                    StringRef("@string/network_downgrade_todo_reconnect"),
                    StringRef("@string/network_downgrade_todo_sa_preferred"),
                ),
                learnMore = StringRef("@string/network_downgrade_learn_more"),
            ),
            sources = emptyList(),
            changelog = listOf(
                ChangelogEntry(1, "2026-11-22", "First version."),
                ChangelogEntry(2, "2026-11-26", "Validation and shadow mode removed; detection logic unchanged."),
                ChangelogEntry(3, "2026-11-27", "A move to no network type (airplane mode, SIM change, modem restart) now clears the signal history, so a quick return on 2G is not reported as a downgrade."),
                ChangelogEntry(4, "2026-11-28", "The analyzer is quiet during an emergency call. The emergency_call_fallback reason and the emergency gate are removed."),
                ChangelogEntry(VERSION, "2026-11-30", "The operator 2G rule moved into this detector as the reasons on_2g_not_learned and on_2g_partner_roaming, and the move off 5G standalone moved here from the SIM ID hiding detector as the reason sa_pushed_to_nsa (quiet during any call). A loss of service now clears the signal history, and the next move after it takes its start type only from a later report. The operator 2G check keeps the roaming state of the last registration, so a stale roaming flag does not read as home."),
            ),
            signals = listOf(
                SignalMapping(REASON_2G, RawSeverity.LOW, SignalClass.MEDIUM, IncidentType.FORCED_2G),
                SignalMapping(REASON_3G, RawSeverity.INFO, SignalClass.WEAK, IncidentType.NETWORK_DOWNGRADED),
                SignalMapping(
                    REASON_NOT_LEARNED, RawSeverity.LOW, SignalClass.MEDIUM, IncidentType.FORCED_2G,
                    gates = OPERATOR_GATES,
                    strings = ReasonStrings(
                        StringRef("@string/network_downgrade_on_2g_title"),
                        StringRef("@string/network_downgrade_on_2g_summary"),
                    ),
                ),
                SignalMapping(
                    REASON_PARTNER_ROAMING, RawSeverity.LOW, SignalClass.MEDIUM, IncidentType.FORCED_2G,
                    gates = OPERATOR_GATES,
                    strings = ReasonStrings(
                        StringRef("@string/network_downgrade_on_2g_title"),
                        StringRef("@string/network_downgrade_on_2g_roaming_summary"),
                    ),
                ),
                SignalMapping(
                    REASON_SA_PUSHED, RawSeverity.LOW, SignalClass.MEDIUM, IncidentType.SIM_ID_REQUESTED,
                    gates = listOf(GateId.COVERAGE_HOLE, GateId.ROAMING_FOREIGN_PLMN),
                    strings = ReasonStrings(
                        StringRef("@string/network_downgrade_sa_push_title"),
                        StringRef("@string/network_downgrade_sa_push_summary"),
                    ),
                    quietDuringEmergencyCall = true,
                    quietDuringCall = true,
                ),
            ),
            tiers = setOf(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5),
            optional = listOf(
                CapabilityId("obs.reg.state"),
                CapabilityId("obs.rrc.redirect"),
                CapabilityId("obs.cell.serving"),
                CapabilityId("obs.cell.signal"),
                CapabilityId("obs.sim.suci_profile"),
                CapabilityId("ctx.two_g_learned"),
                CapabilityId("ctx.journal"),
            ),
            implementation = "kotlin:" + NetworkDowngradeAnalyzer::class.java.name,
        )

        /** The proto value of [type] when it is a known cellular network type, else null. */
        internal fun known(type: NetType): Int? = when (type) {
            NetType.NET_TYPE_GSM, NetType.NET_TYPE_UMTS, NetType.NET_TYPE_LTE,
            NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NR_SA,
            -> type.value
            else -> null
        }

        /**
         * The proto value of [type] for the 5G standalone view: every type except unknown and none,
         * as the SIM ID detector read it. Null for unknown and none.
         */
        internal fun anyKnown(type: NetType): Int? = when (type) {
            NetType.NET_TYPE_UNSPECIFIED, NetType.NET_TYPE_NONE -> null
            else -> type.value
        }

        /** Keeps the NR standalone samples of the look-back before [nowNs]. */
        internal fun pruneSa(samples: List<NrSample>, nowNs: Long): List<NrSample> =
            samples.filter { saturatingSub(nowNs, it.atNs) <= LOOK_BACK_NS }

        internal fun isModern(type: Int): Boolean =
            type == NetType.NET_TYPE_LTE.value || type == NetType.NET_TYPE_NR_NSA.value || type == NetType.NET_TYPE_NR_SA.value

        internal fun isLegacy(type: Int): Boolean = type == NetType.NET_TYPE_GSM.value || type == NetType.NET_TYPE_UMTS.value

        /** Adds [sample]; the oldest samples go when the list is full. */
        internal fun addSample(samples: List<RsrpSample>, sample: RsrpSample): List<RsrpSample> =
            (samples + sample).takeLast(NetworkDowngradeState.MAX_SAMPLES)

        /** Keeps the samples of the look-back before [nowNs]. */
        internal fun prune(samples: List<RsrpSample>, nowNs: Long): List<RsrpSample> =
            samples.filter { saturatingSub(nowNs, it.atNs) <= LOOK_BACK_NS }

        /** The rank of a proto confidence value: high 3, medium 2, low 1, unknown 0. */
        internal fun rank(confidence: Int): Int = AnalyzerSupport.rank(Confidence.fromValue(confidence) ?: Confidence.CONFIDENCE_UNSPECIFIED)

        private fun lowest(eventConfidence: Int, sampleRank: Int): Confidence =
            when (minOf(rank(eventConfidence), sampleRank)) {
                3 -> Confidence.CONFIDENCE_HIGH
                2 -> Confidence.CONFIDENCE_MEDIUM
                else -> Confidence.CONFIDENCE_LOW
            }
    }
}
