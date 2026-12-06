package dev.nightjar.mast.detection.analyzers.good_radio_deregistration

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport
import dev.nightjar.mast.detection.analyzers.good_radio_deregistration.GoodRadioDeregistrationState.Companion.NONE
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import javax.inject.Inject

/**
 * Deregistration with good radio: the network takes the SIM off service while the signal is
 * strong and no reject, user action or NightJar action explains it.
 *
 * - Good signal: the median RSRP of the serving-cell readings of the last [HISTORY_NS] is at least
 *   [GOOD_RSRP_DBM]. A reading outside [MIN_RSRP_DBM] to [MAX_RSRP_DBM] (for example an absent
 *   value) is not known and is skipped. Neighbour cells do not count.
 * - A serving cell of a type with no RSRP (2G or 3G) clears the readings: an old good LTE or NR
 *   history never explains a loss after a move to 2G or 3G.
 * - Loss: NO_SERVICE, DEREGISTERED, LIMITED_SERVICE or EMERGENCY_ONLY with the SIM present.
 *   DENIED is not a loss: the reject detectors own a rejected registration. Every loss clears the
 *   readings, so the next finding needs a new good history.
 * - Minimum duration: a qualified loss waits as the pending loss. The next event of the SIM decides
 *   by event time, with no timer: at [MIN_LOSS_NS] or more after the loss the finding comes with
 *   that event. Before that, a return to service (registered, or denied) or a suppressing event
 *   below ends the pending loss with no finding. A loss state that follows another keeps the first.
 * - The other SIM: when the phone has a second active SIM (any operator), the finding needs that
 *   SIM to be without service too (no service, searching, deregistered, limited or emergency only)
 *   when the loss is judged. One SIM that is out of service while the other is in service, or in an
 *   unknown state, is an outage of one network and gives no finding. The pending loss then waits
 *   for the next event of the SIM, up to a return to service or a suppressing event. The context
 *   gives the other SIM also when it is out of service, so the finding tag
 *   [TAG_OTHER_SIM_OUT] names a state that was read. A phone with one SIM has no other SIM to ask:
 *   the minimum duration alone decides.
 * - Suppressed by: a reject in the prior [REJECT_WINDOW_NS] (a network detach or deregistration
 *   is not such a reject, see below), a radio power change (airplane mode), a modem restart or
 *   crash, a monitoring gap, a SIM change, a NightJar action or a network type change made by the
 *   user or NightJar in the prior [ACTION_WINDOW_NS]. The windows include their start. A modem
 *   restart, crash or monitoring gap also clears the signal history. A radio that is off (airplane
 *   mode, or radio power off) and an open NightJar transaction suppress for as long as they last
 *   (an open transaction at most [AnalyzerSupport.OPEN_TXN_MAX_AGE_NS] after the last journal event).
 * - Unknown is never safe: in the first [ACTION_WINDOW_NS] after the analyzer starts (or after a
 *   time jump backwards of more than [CLOCK_BACK_NS], or a state that does not parse) a suppressing
 *   event could be missing, so no finding comes. A smaller step back is events of different sources
 *   that arrive out of order: they count at their own time.
 * - Detach cause: the `detach_cause` of the registration event, else the cause of a network detach
 *   or deregistration (a reject with that procedure) in the prior [REJECT_WINDOW_NS]. The cause
 *   is the one format argument of the finding. With no cause the finding has no format argument.
 * - [REASON_SUSPECT] instead of [REASON_PLAIN] when the context names the serving cell as a
 *   suspect cell (a cell of an open tower incident). It carries the [TAG_SUSPECT_CELL] tag. When
 *   the suspect cells are not known, the plain reason is used.
 * - Events below MEDIUM confidence give no reading and no finding. They still suppress.
 */
class GoodRadioDeregistrationAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CapabilityId("obs.reg.state"), CapabilityId("obs.cell.signal")),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(GoodRadioDeregistrationDescriptor.YAML) }

    override fun initialState(): ByteArray = GoodRadioDeregistrationState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        if (!isConsumed(event)) return AnalyzerStep.unchanged(state)
        val now = event.ts_elapsed_ns
        val decoded = GoodRadioDeregistrationState.decode(state)
        // Events of different sources (modem, framework, hook) can arrive a little out of order. Only
        // a step back of more than CLOCK_BACK_NS is a time jump (a new boot).
        val jumped = decoded.lastNs != NONE && now < AnalyzerSupport.saturatingSub(decoded.lastNs, CLOCK_BACK_NS)
        val restart = jumped || decoded.startNs == NONE
        val base = if (restart) GoodRadioDeregistrationState(startNs = now) else decoded
        val latest = if (restart) now else maxOf(decoded.lastNs, now)
        val old = base.copy(lastNs = latest, readings = base.readings.filter { inWindow(latest, it.atNs, HISTORY_NS) })
        val usable = AnalyzerSupport.rank(event.confidence) >= AnalyzerSupport.RANK_MEDIUM

        // The loss that waits for its minimum duration is judged first, by the time of this event.
        val pending = old.pending
        var judged = old
        var emitted: Finding? = null
        if (pending != null) {
            val longEnough = AnalyzerSupport.saturatingSub(now, pending.atNs) >= MIN_LOSS_NS
            if (longEnough && otherSimAgrees(ctx)) {
                emitted = finding(old, pending, event, ctx)
                judged = old.copy(pending = null)
            } else if (endsLoss(event)) {
                // Too short, or only this SIM lost service: no finding.
                judged = old.copy(pending = null)
            }
        }
        val next = apply(judged, event, ctx, now, usable)
        return AnalyzerStep(next.encode(), listOfNotNull(emitted))
    }

    /** [old] after [event], with no finding: a qualified loss becomes the pending loss. */
    private fun apply(
        old: GoodRadioDeregistrationState,
        event: NormalizedEvent,
        ctx: SimContext,
        now: Long,
        usable: Boolean,
    ): GoodRadioDeregistrationState {
        event.cell_observed?.let { return onCell(old, it, event, usable) }
        event.reject_received?.let { return onReject(old, it, now) }
        event.radio_power_changed?.let { power ->
            return old.copy(powerNs = now, radioOff = power.airplane_mode || !power.radio_on)
        }
        // A modem restart or crash and a gap in the monitoring end the signal history (its readings came
        // from before) and start the same settle time as a radio power change.
        if (event.modem_crash != null || event.monitoring_gap != null) return old.copy(powerNs = now, readings = emptyList())
        if (event.sim_changed != null) return old.copy(simNs = now)
        event.enforcement_event?.let { return onEnforcement(old, it, now) }
        event.net_type_changed?.let { change -> return if (ownChange(change)) old.copy(ownNetTypeNs = now) else old }
        val registration = event.registration_state ?: return old
        if (registration.state !in LOSS) return old
        val cleared = old.copy(readings = emptyList())
        // A loss that continues (for example no service, then limited service) keeps the first loss.
        if (old.pending != null) return cleared
        if (!usable || !registration.sim_present || !goodHistory(old) || suppressed(old, now)) return cleared
        val loss = PendingLoss(
            atNs = now,
            evidenceSeqs = (old.readings.map { it.seq } + event.seq).distinct().sorted().takeLast(PendingLoss.MAX_EVIDENCE),
            cell = old.lastCell ?: ctx.cellKey,
            cause = registration.detach_cause?.takeIf { it in 1..MAX_NAS_CAUSE },
            high = event.confidence == Confidence.CONFIDENCE_HIGH,
            wallMs = event.ts_wall_ms.coerceAtLeast(0L),
        )
        return cleared.copy(pending = loss)
    }

    /**
     * True when [event], before the minimum duration, ends the pending loss with no finding: the
     * service came back (registered, or denied, which the reject detectors own), or a suppressing
     * event explains the loss (a reject, a radio power change, a modem restart or crash, a monitoring
     * gap, a SIM change, a NightJar action or an own network type change). A network detach does not
     * end it: it is the event this detector looks for.
     */
    private fun endsLoss(event: NormalizedEvent): Boolean {
        event.registration_state?.let { return it.state in BACK }
        event.reject_received?.let { return it.procedure !in NETWORK_DETACH }
        event.net_type_changed?.let { return ownChange(it) }
        return event.radio_power_changed != null || event.modem_crash != null || event.monitoring_gap != null ||
            event.sim_changed != null || event.enforcement_event != null
    }

    private fun ownChange(change: NetTypeChanged): Boolean =
        change.reason == NetTypeChanged.Reason.REASON_USER_POLICY || change.reason == NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** No time-based work: only an event changes the state. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun isConsumed(event: NormalizedEvent): Boolean =
        event.cell_observed != null || event.registration_state != null || event.reject_received != null ||
            event.radio_power_changed != null || event.sim_changed != null || event.enforcement_event != null ||
            event.net_type_changed != null || event.modem_crash != null || event.monitoring_gap != null

    /**
     * A journal event is a change that NightJar made, or is making. It starts the action window.
     * The phase decides the open transactions: a step that ends the transaction closes it, any other
     * step (and a drift, which has no transaction of its own to close) leaves it or opens it.
     */
    private fun onEnforcement(old: GoodRadioDeregistrationState, step: EnforcementEvent, now: Long): GoodRadioDeregistrationState =
        when (step.phase) {
            // Drift is a change that NightJar found, not one that it made: no transaction opens.
            EnforcementEvent.Phase.PHASE_DRIFT -> old.copy(enforcementNs = now)
            EnforcementEvent.Phase.PHASE_COMMITTED,
            EnforcementEvent.Phase.PHASE_ABORTED,
            EnforcementEvent.Phase.PHASE_FAILED,
            EnforcementEvent.Phase.PHASE_REVERTED,
            -> old.copy(enforcementNs = now, openTxns = old.openTxns - step.txn_id)
            else -> old.copy(
                enforcementNs = now,
                openTxns = AnalyzerSupport.addOpenTxn(old.openTxns, step.txn_id, GoodRadioDeregistrationState.MAX_OPEN_TXNS),
            )
        }

    private fun onCell(old: GoodRadioDeregistrationState, cell: CellObserved, event: NormalizedEvent, usable: Boolean): GoodRadioDeregistrationState {
        if (!cell.serving || !usable) return old
        val withCell = cell.cell?.let { old.copy(lastCell = it) } ?: old
        // RSRP has no meaning on 2G or 3G. Such a serving cell makes the LTE and NR readings stale.
        if (cell.cell?.net_type == NetType.NET_TYPE_GSM || cell.cell?.net_type == NetType.NET_TYPE_UMTS) {
            return withCell.copy(readings = emptyList())
        }
        if (cell.rsrp !in MIN_RSRP_DBM..MAX_RSRP_DBM) return withCell
        val readings = (withCell.readings + Reading(cell.rsrp, event.ts_elapsed_ns, event.seq)).takeLast(GoodRadioDeregistrationState.MAX_READINGS)
        return withCell.copy(readings = readings)
    }

    private fun onReject(old: GoodRadioDeregistrationState, reject: RejectReceived, now: Long): GoodRadioDeregistrationState =
        if (reject.procedure in NETWORK_DETACH) {
            old.copy(detachNs = now, detachCause = reject.cause.takeIf { it in 1..MAX_NAS_CAUSE })
        } else {
            old.copy(rejectNs = now)
        }

    private fun goodHistory(s: GoodRadioDeregistrationState): Boolean {
        if (s.readings.isEmpty()) return false
        val sorted = s.readings.map { it.rsrp }.sorted()
        val middle = sorted.size / 2
        // The median of an even count is the mean of the two middle values; compare twice the value.
        val twiceMedian = if (sorted.size % 2 == 1) 2 * sorted[middle] else sorted[middle - 1] + sorted[middle]
        return twiceMedian >= 2 * GOOD_RSRP_DBM
    }

    /**
     * True when the other SIM, if the phone has one, is without service too. The context gives the
     * other SIM also when it is out of service (a SIM in its slot that reported a registration
     * state). With no other SIM (one SIM, or an empty second slot) there is nothing to compare, so
     * the answer is true. A state of the other SIM that is not known (too old) is not "without
     * service": the answer is false.
     */
    private fun otherSimAgrees(ctx: SimContext): Boolean {
        val other = ctx.otherSim ?: return true
        return other.registrationState in OUT_OF_SERVICE
    }

    private fun suppressed(s: GoodRadioDeregistrationState, now: Long): Boolean =
        s.radioOff ||
            AnalyzerSupport.openTxnActive(s.openTxns, s.enforcementNs, NONE, now) ||
            AnalyzerSupport.saturatingSub(now, s.startNs) < ACTION_WINDOW_NS ||
            inWindow(now, s.rejectNs, REJECT_WINDOW_NS) ||
            inWindow(now, s.powerNs, ACTION_WINDOW_NS) ||
            inWindow(now, s.simNs, ACTION_WINDOW_NS) ||
            inWindow(now, s.enforcementNs, ACTION_WINDOW_NS) ||
            inWindow(now, s.ownNetTypeNs, ACTION_WINDOW_NS)

    /**
     * The finding of [loss], made at [event], the first event at least [MIN_LOSS_NS] after the loss.
     * A network detach counts from [REJECT_WINDOW_NS] before the loss up to [event].
     */
    private fun finding(s: GoodRadioDeregistrationState, loss: PendingLoss, event: NormalizedEvent, ctx: SimContext): Finding {
        val now = event.ts_elapsed_ns
        val networkDetach = s.detachNs != NONE &&
            s.detachNs >= AnalyzerSupport.saturatingSub(loss.atNs, REJECT_WINDOW_NS) && s.detachNs <= now
        val cause = loss.cause ?: s.detachCause.takeIf { networkDetach }
        val cell = loss.cell ?: ctx.cellKey
        val suspect = cell != null && ctx.suspectCells?.any { sameCell(it, cell) } == true
        val reason = if (suspect) REASON_SUSPECT else REASON_PLAIN
        val tags = buildList {
            if (suspect) add(TAG_SUSPECT_CELL)
            add(if (cause != null) "$ID.cause.network" else "$ID.cause.none")
            if (networkDetach) add("$ID.network_detach")
            // The finding needs the other SIM without service, so the tag names a state that was read.
            if (ctx.otherSim?.registrationState in OUT_OF_SERVICE) add(TAG_OTHER_SIM_OUT)
        }
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.LOW,
            signalClass = SignalClass.MEDIUM,
            incidentType = IncidentType.SERVICE_DROPPED,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = "$ID.$reason",
            tags = tags,
            clusterKey = AnalyzerSupport.clusterKeyOf(cell) ?: Finding.NO_CLUSTER,
            evidenceSeqs = loss.evidenceSeqs,
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = if (loss.high) Confidence.CONFIDENCE_HIGH else Confidence.CONFIDENCE_MEDIUM,
            cellKey = cell,
            tsElapsedNs = now,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
            formatArgs = listOfNotNull(cause?.let { FindingFormatArg.Count(it.toLong()) }),
        )
    }

    companion object {
        const val ID: String = "good_radio_deregistration"
        const val VERSION: Int = 7
        const val REASON_PLAIN: String = "dereg_good_radio"
        const val REASON_SUSPECT: String = "dereg_good_radio_suspect_cell"

        /** The tag that the tower actions read. */
        const val TAG_SUSPECT_CELL: String = "suspect_cell"

        /** On a finding of a phone with two active SIMs: the other SIM was without service too. */
        const val TAG_OTHER_SIM_OUT: String = "$ID.other_sim_out"

        const val GOOD_RSRP_DBM: Int = -100
        const val MIN_RSRP_DBM: Int = -156
        const val MAX_RSRP_DBM: Int = -31

        /** The signal history: one minute. */
        const val HISTORY_NS: Long = 60_000_000_000L

        /** A reject this soon before the loss explains it. */
        const val REJECT_WINDOW_NS: Long = 5_000_000_000L

        /** A user or NightJar action this soon before the loss explains it. */
        const val ACTION_WINDOW_NS: Long = 60_000_000_000L

        /** A step back in elapsed time larger than this is a time jump (a new boot), not late events. */
        const val CLOCK_BACK_NS: Long = 30_000_000_000L

        /**
         * A loss must last this long, by event time, to give a finding: a short "no service" during a
         * normal move between network types, or a tune-away of a dual-SIM phone, gives none. Such
         * outages of 15 to 20 s are common with good signal.
         */
        const val MIN_LOSS_NS: Long = 60_000_000_000L

        /** The largest 3GPP NAS cause: the cause is one octet. */
        const val MAX_NAS_CAUSE: Int = 255

        private val LOSS: Set<RegistrationState.State> = setOf(
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_DEREGISTERED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
        )

        /**
         * States of the other SIM that count as "without service": a loss as above, and searching.
         * Denied is not in the list: a rejected registration is a reject, not a loss of service.
         */
        private val OUT_OF_SERVICE: Set<RegistrationState.State> = LOSS + RegistrationState.State.STATE_SEARCHING

        /** Registration states that end a loss: in service again, or a denial that the reject detectors own. */
        private val BACK: Set<RegistrationState.State> = setOf(
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
            RegistrationState.State.STATE_CONNECTED,
            RegistrationState.State.STATE_IDLE,
            RegistrationState.State.STATE_DENIED,
        )

        private val NETWORK_DETACH: Set<RejectReceived.Procedure> = setOf(
            RejectReceived.Procedure.PROCEDURE_DETACH_NW,
            RejectReceived.Procedure.PROCEDURE_DEREGISTRATION_NW,
        )

        private fun inWindow(now: Long, at: Long, windowNs: Long): Boolean =
            at != NONE && AnalyzerSupport.saturatingSub(now, at) in 0..windowNs

        /** Two cells are the same when their cluster keys match, so extra fields do not matter. */
        private fun sameCell(a: CellKey, b: CellKey): Boolean {
            val keyA = AnalyzerSupport.clusterKeyOf(a)
            return keyA != null && keyA == AnalyzerSupport.clusterKeyOf(b)
        }
    }
}
