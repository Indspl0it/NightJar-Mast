package dev.nightjar.mast.detection.analyzers.location_mismatch

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport
import dev.nightjar.mast.detection.analyzers.location_inconsistent_cell.LocationInconsistentCellAnalyzer
import dev.nightjar.mast.detection.analyzers.location_inconsistent_cell.LocationInconsistentCellState
import dev.nightjar.mast.detection.analyzers.positioning_disagreement.PositioningDisagreementAnalyzer
import dev.nightjar.mast.detection.analyzers.positioning_disagreement.PositioningDisagreementState
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryAnalyzer
import nightjar.contract.v1.NormalizedEvent
import javax.inject.Inject

/**
 * The location mismatch detector: one analyzer and one switch for two groups of reasons.
 *
 * - Tower group, from the tower check: `far_from_prior` (the serving tower is far from the place
 *   where this phone saw it before) and `impossible_speed` (consecutive serving towers imply a
 *   speed that is not possible on the ground).
 * - Position group, from the position check: `position_disagreement` (the network position is far
 *   from the satellite or Wi-Fi position) and `nfw_position_context` (a location delivery to the
 *   network while a disagreement is open).
 *
 * The two checks keep their own logic, their own tests and their own memory. This class gives every
 * event to both checks, joins their findings under one analyzer ID, and keeps both memories in one
 * checkpoint. The checks do not see each other's memory, so one cannot change the result of the
 * other.
 *
 * History ([HistoryAnalyzer]): only the history of the tower check, which is the learned places and
 * the age of the last report of each place. It is saved apart from the checkpoint and comes back
 * after a lane reset (a monitoring gap, a lost SIM context) and after a restart of the phone, so a
 * reported place stays quiet over a gap. The position check keeps only machine state (an open
 * disagreement), which a lane reset and a restart of the phone drop.
 */
class LocationMismatchAnalyzer @Inject constructor() : Analyzer, HistoryAnalyzer {

    private val tower = LocationInconsistentCellAnalyzer()
    private val position = PositioningDisagreementAnalyzer()

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CapabilityId("obs.loc.position")),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor get() = DESCRIPTOR

    override fun initialState(): ByteArray = LocationMismatchState(tower.initialState(), position.initialState()).encode()

    override val historyVersion: Int = HISTORY_VERSION

    override fun exportHistory(state: ByteArray): ByteArray? = historyOf(state)

    override fun importHistory(history: ByteArray): ByteArray? = historyOf(history)

    // The history is a state with the history of the tower check (the places and the ages of their
    // reports) and a new position memory, so one function reads both. Bytes that do not parse, or a
    // tower memory with no places, give null.
    private fun historyOf(bytes: ByteArray): ByteArray? {
        val memory = LocationMismatchState.decode(bytes) ?: return null
        val towerHistory = tower.exportHistory(memory.tower) ?: return null
        return LocationMismatchState(towerHistory, position.initialState()).encode()
    }

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val memory = memoryOf(state)
        val towerStep = tower.onEvent(event, ctx, memory.tower, nowNs)
        // The descriptor minimum is LOW for the tower check (flight context). The position check
        // never sees a fix or a location delivery of low confidence, as before the two checks joined.
        val positionStep = if (isBelowPositionMinimum(event)) {
            AnalyzerStep.unchanged(memory.position)
        } else {
            position.onEvent(event, ctx, memory.position, nowNs)
        }
        return join(towerStep, positionStep)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val memory = memoryOf(state)
        return join(tower.onTick(ctx, memory.tower, nowNs), position.onTick(ctx, memory.position, nowNs))
    }

    /** The earlier of the deadlines of the two checks. Memory that does not parse has none. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? {
        val memory = LocationMismatchState.decode(state) ?: return null
        return listOfNotNull(
            tower.nextDeadlineNs(memory.tower, nowNs),
            position.nextDeadlineNs(memory.position, nowNs),
        ).minOrNull()
    }

    private fun isBelowPositionMinimum(event: NormalizedEvent): Boolean =
        (event.position_observed != null || event.location_request != null) &&
            AnalyzerSupport.rank(event.confidence) < AnalyzerSupport.RANK_MEDIUM

    /** The memory in [state], or a fresh memory when the bytes do not parse. */
    private fun memoryOf(state: ByteArray): LocationMismatchState =
        LocationMismatchState.decode(state) ?: LocationMismatchState(tower.initialState(), position.initialState())

    private fun join(towerStep: AnalyzerStep, positionStep: AnalyzerStep): AnalyzerStep = AnalyzerStep(
        state = LocationMismatchState(towerStep.state, positionStep.state).encode(),
        findings = (towerStep.findings + positionStep.findings).map(::relabel),
    )

    /** A finding of one check, labelled as a finding of this analyzer. The reason and the evidence stay. */
    private fun relabel(finding: Finding): Finding =
        finding.copy(analyzerId = ID, analyzerVersion = VERSION, signalKey = "$ID.${finding.reason}")

    companion object {
        /** The descriptor ID and the Hilt map key. */
        const val ID: String = "location_mismatch"

        /** The descriptor version. */
        const val VERSION: Int = 3

        /**
         * The version of the history bytes. It stays at 1: the places in a history of the earlier
         * format are still read, so the learned places stay over the update.
         */
        const val HISTORY_VERSION: Int = 1

        /** The ID of the former tower check. Its checkpoint carries over to this analyzer. */
        const val FORMER_TOWER_ID: String = LocationInconsistentCellAnalyzer.ID

        /** The ID of the former position check. Its checkpoint carries over to this analyzer. */
        const val FORMER_POSITION_ID: String = PositioningDisagreementAnalyzer.ID

        /** The descriptor, the same as `assets/analyzers/location-mismatch.yaml`. A unit test checks that. */
        val DESCRIPTOR: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(LocationMismatchDescriptor.YAML) }

        /**
         * The checkpoint of this analyzer from the checkpoints of the two former checks, so that the
         * learned tower places and the open position state stay. A check with no saved state starts
         * empty. The memory formats of the checks did not change.
         */
        fun stateFromFormer(towerState: ByteArray?, positionState: ByteArray?): ByteArray = LocationMismatchState(
            tower = towerState ?: LocationInconsistentCellState().encode(),
            position = positionState ?: PositioningDisagreementState().encode(),
        ).encode()
    }
}
