package dev.nightjar.mast.detection.analyzers.sim_swap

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
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryAnalyzer
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SimChanged
import javax.inject.Inject

/**
 * Finds a SIM swap or a subscriber identity change, per SIM slot. It keeps only the hashes from
 * the events, never the identifiers.
 *
 * - [REASON_AFTER_OUTAGE]: the SIM serial or subscriber identity hash changes after 300 seconds or
 *   more of no service with a SIM present, before service returns or within 60 seconds after.
 *   Information only: the row asks "Was this you?".
 * - [REASON_CHANGED]: the hash changes without such an outage. Information only, the same row.
 *   The user swaps SIMs, and a multi-IMSI SIM changes identity abroad, so this never raises a
 *   verdict. A real operator side SIM swap shows as a lockout, which the SIM lockout detector
 *   reports.
 * - [REASON_ESIM]: an eSIM profile is added or enabled by the user or by an unknown starter.
 *   Information only: the row asks "Was this you?". [REASON_ESIM_NOT_USER] when the source says
 *   the user did not start it.
 * - No finding: the first SIM of a slot, a removal, a profile disable or delete, the same hashes,
 *   an unspecified change, an empty hash where the change needs one, and an unknown slot.
 * - A time jump backwards ends the outage.
 * - Findings below medium confidence are not made.
 *
 * The hashes of each slot are history ([HistoryAnalyzer]): they are saved apart from the checkpoint,
 * so a SIM that is swapped while the phone is off is seen at the next start. The outage times are
 * machine state, and a restart of the phone drops them.
 */
class SimSwapAnalyzer @Inject constructor() : Analyzer, HistoryAnalyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CapabilityId("obs.sim.identity"), CapabilityId("obs.esim.profiles")),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(SimSwapDescriptor.YAML) }

    override fun initialState(): ByteArray = SimSwapState().encode()

    override val historyVersion: Int = HISTORY_VERSION

    override fun exportHistory(state: ByteArray): ByteArray? = historyOf(state)

    override fun importHistory(history: ByteArray): ByteArray? = historyOf(history)

    // The history is a state with the hashes only, so one function reads both. Bytes that do not
    // parse decode to an empty state, and a state with no hash has nothing to keep: both give null.
    private fun historyOf(bytes: ByteArray): ByteArray? =
        SimSwapState.decode(bytes).historyOnly().takeIf { it.slots.isNotEmpty() }?.encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val slot = event.sim
        if (slot !in 0 until MAX_SLOTS) return AnalyzerStep.unchanged(state)
        val old = SimSwapState.decode(state)
        val record = settleClock(old.slot(slot), event.ts_elapsed_ns)
        val change = event.sim_changed
        val registration = event.registration_state
        return when {
            change != null -> onChange(old, record, change, event, ctx)
            registration != null -> AnalyzerStep(old.with(onRegistration(record, registration, event.ts_elapsed_ns)).encode())
            else -> AnalyzerStep.unchanged(state)
        }
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** The tick keeps the state as it is, so only an event has work. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun settleClock(record: SlotRecord, now: Long): SlotRecord {
        // A time jump backwards ends the outage.
        val jumped = record.lastNs != Long.MIN_VALUE && now < record.lastNs
        val base = if (jumped) record.copy(outageStartNs = null, longOutageEndNs = null) else record
        return base.copy(lastNs = now)
    }

    private fun onRegistration(record: SlotRecord, registration: RegistrationState, now: Long): SlotRecord {
        val outage = registration.sim_present && registration.state in OUTAGE_STATES
        if (outage) return if (record.outageStartNs == null) record.copy(outageStartNs = now) else record
        val start = record.outageStartNs ?: return record
        val long = now - start >= MIN_OUTAGE_NS
        return record.copy(outageStartNs = null, longOutageEndNs = if (long) now else record.longOutageEndNs)
    }

    private fun onChange(old: SimSwapState, record: SlotRecord, change: SimChanged, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        when (change.change) {
            SimChanged.Change.CHANGE_ESIM_PROFILE_ADDED, SimChanged.Change.CHANGE_ESIM_PROFILE_ENABLED -> {
                val reason = if (change.user_initiated == false) REASON_ESIM_NOT_USER else REASON_ESIM
                return step(old.with(record), reason, listOf(event.seq), event, ctx)
            }
            SimChanged.Change.CHANGE_INSERTED,
            SimChanged.Change.CHANGE_ICCID_CHANGED,
            SimChanged.Change.CHANGE_IMSI_CHANGED,
            -> Unit
            // Removal, profile disable or delete, and unspecified: no finding, the hashes stay.
            else -> return AnalyzerStep(old.with(record).encode())
        }
        val iccid = hexOf(change.iccid_hash)
        val imsi = hexOf(change.imsi_hash)
        val missing = when (change.change) {
            SimChanged.Change.CHANGE_ICCID_CHANGED -> iccid == null
            SimChanged.Change.CHANGE_IMSI_CHANGED -> imsi == null
            else -> iccid == null && imsi == null
        }
        if (missing) return AnalyzerStep(old.with(record).encode())
        val changed = differs(record.iccidHash, iccid) || differs(record.imsiHash, imsi)
        val stored = record.copy(iccidHash = iccid ?: record.iccidHash, imsiHash = imsi ?: record.imsiHash)
        if (!changed) return AnalyzerStep(old.with(stored).encode())
        val now = event.ts_elapsed_ns
        val start = record.outageStartNs
        val ongoing = start != null && now - start >= MIN_OUTAGE_NS
        val justEnded = record.longOutageEndNs?.let { (now - it) in 0..AFTER_OUTAGE_NS } == true
        val reason = if (ongoing || justEnded) REASON_AFTER_OUTAGE else REASON_CHANGED
        val next = stored.copy(longOutageEndNs = null)
        return step(old.with(next), reason, listOf(event.seq), event, ctx)
    }

    private fun step(state: SimSwapState, reason: String, evidence: List<Long>, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        val confidence = if (event.confidence == Confidence.CONFIDENCE_UNSPECIFIED) Confidence.CONFIDENCE_LOW else event.confidence
        if (confidence == Confidence.CONFIDENCE_LOW) return AnalyzerStep(state.encode())
        val finding = Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = when (reason) {
                REASON_ESIM_NOT_USER -> RawSeverity.LOW
                else -> RawSeverity.INFO
            },
            signalClass = when (reason) {
                REASON_ESIM_NOT_USER -> SignalClass.MEDIUM
                else -> SignalClass.WEAK
            },
            incidentType = if (reason == REASON_ESIM_NOT_USER) IncidentType.SIM_COMMAND else IncidentType.INFO_ONLY,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = if (reason == REASON_ESIM || reason == REASON_ESIM_NOT_USER) PHENOMENON_ESIM else PHENOMENON_SWAP,
            tags = emptyList(),
            clusterKey = Finding.NO_CLUSTER,
            evidenceSeqs = evidence.distinct(),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = confidence,
            cellKey = null,
            tsElapsedNs = event.ts_elapsed_ns,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
        )
        return AnalyzerStep(state.encode(), listOf(finding))
    }

    private fun differs(known: String?, seen: String?): Boolean = known != null && seen != null && known != seen

    private fun hexOf(hash: IdHash?): String? = hash?.value_?.takeIf { it.size > 0 }?.hex()

    companion object {
        const val ID: String = "sim_swap"
        const val VERSION: Int = 4

        /** The version of the history bytes. */
        const val HISTORY_VERSION: Int = 1
        const val REASON_AFTER_OUTAGE: String = "identity_changed_after_outage"
        const val REASON_CHANGED: String = "identity_changed"
        const val REASON_ESIM: String = "esim_profile_change"
        const val REASON_ESIM_NOT_USER: String = "esim_profile_change_not_user"
        const val PHENOMENON_SWAP: String = "sim_swap.identity_changed"
        const val PHENOMENON_ESIM: String = "sim_swap.esim_profile"

        /** The most SIM slots the analyzer keeps. */
        const val MAX_SLOTS: Int = 4

        /** The shortest outage that counts: 300 seconds. */
        const val MIN_OUTAGE_NS: Long = 300_000_000_000L

        /** A change up to 60 seconds after a long outage ends still counts as after the outage. */
        const val AFTER_OUTAGE_NS: Long = 60_000_000_000L

        private val OUTAGE_STATES: Set<RegistrationState.State> = setOf(
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_SEARCHING,
            RegistrationState.State.STATE_DENIED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            RegistrationState.State.STATE_DEREGISTERED,
        )
    }
}
