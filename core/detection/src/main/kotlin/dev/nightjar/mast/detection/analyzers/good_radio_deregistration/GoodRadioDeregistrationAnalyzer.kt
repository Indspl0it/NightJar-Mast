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
 * - Loss: NO_SERVICE, DEREGISTERED, LIMITED_SERVICE or EMERGENCY_ONLY with the SIM present.
 *   DENIED is not a loss: the reject detectors own a rejected registration. Every loss clears the
 *   readings, so the next finding needs a new good history.
 * - Minimum duration: a qualified loss waits as the pending loss. The next event of the SIM decides
 *   by event time, with no timer: at [MIN_LOSS_NS] or more after the loss the finding comes with
 *   that event. Before that, a return to service (registered, or denied) or a suppressing event
 *   below ends the pending loss with no finding. A loss state that follows another keeps the first.
 * - Suppressed by: a reject in the prior [REJECT_WINDOW_NS] (a network detach or deregistration
 *   is not such a reject, see below), a radio power change (airplane mode), a modem restart or
 *   crash, a monitoring gap, a SIM change, a NightJar action or a network type change made by the
 *   user or NightJar in the prior [ACTION_WINDOW_NS]. The windows include their start. A modem
 *   restart, crash or monitoring gap also clears the signal history.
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
            if (AnalyzerSupport.saturatingSub(now, pending.atNs) >= MIN_LOSS_NS) {
                emitted = finding(old, pending, event, ctx)
                judged = old.copy(pending = null)
            } else if (endsLoss(event)) {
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
        if (event.radio_power_changed != null) return old.copy(powerNs = now)
        // A modem restart or crash and a gap in the monitoring end the signal history (its readings came
        // from before) and start the same settle time as a radio power change.
        if (event.modem_crash != null || event.monitoring_gap != null) return old.copy(powerNs = now, readings = emptyList())
        if (event.sim_changed != null) return old.copy(simNs = now)
        if (event.enforcement_event != null) return old.copy(enforcementNs = now)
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

    private fun onCell(old: GoodRadioDeregistrationState, cell: CellObserved, event: NormalizedEvent, usable: Boolean): GoodRadioDeregistrationState {
        if (!cell.serving || !usable) return old
        val withCell = cell.cell?.let { old.copy(lastCell = it) } ?: old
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

    private fun suppressed(s: GoodRadioDeregistrationState, now: Long): Boolean =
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
        const val VERSION: Int = 5
        const val REASON_PLAIN: String = "dereg_good_radio"
        const val REASON_SUSPECT: String = "dereg_good_radio_suspect_cell"

        /** The tag that the tower actions read. */
        const val TAG_SUSPECT_CELL: String = "suspect_cell"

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
         * normal move between network types gives none. The same wait as the jamming analyzer.
         */
        const val MIN_LOSS_NS: Long = 15_000_000_000L

        /** The largest 3GPP NAS cause: the cause is one octet. */
        const val MAX_NAS_CAUSE: Int = 255

        private val LOSS: Set<RegistrationState.State> = setOf(
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_DEREGISTERED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
        )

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
