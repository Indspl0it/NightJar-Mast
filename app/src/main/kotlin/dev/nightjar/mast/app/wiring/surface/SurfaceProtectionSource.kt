package dev.nightjar.mast.app.wiring.surface

import dev.nightjar.mast.alerts.state.ProtectionState
import dev.nightjar.mast.alerts.state.ProtectionSubtitle
import dev.nightjar.mast.alerts.state.VerdictShape
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.read.SimStatus
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.surface.tile.SurfaceProtection
import dev.nightjar.mast.ui.surface.tile.SurfaceShape
import dev.nightjar.mast.ui.surface.tile.SurfaceSim
import dev.nightjar.mast.ui.surface.tile.SurfaceSubtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.shareIn
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged

/**
 * The surface state of the quick settings tile and the home screen widget: the protection state of
 * the alerts module ([ProtectionState]) in the types of the surface module.
 *
 * - The first value is the "not known" state ([UNKNOWN]), so the tile and the widget show
 *   something at once and never show "all clear" before the inputs are read.
 * - A protection state flow that fails is logged, the "not known" state is shown, and the flow is
 *   collected again at the next [resume] event (app in the foreground, phone unlocked, bridge up). The surface flow never ends while the app process lives.
 * - A state that the surface types refuse maps to [UNKNOWN] too; mapping never throws.
 * - One upstream collection is shared by all collectors while one collects, and for
 *   [STOP_TIMEOUT_MS] after the last one stops.
 *
 * @param states the protection state of the alerts module. Called again after each failure.
 * @param scope the scope that holds the shared collection.
 * @param resume the events after which a failed or ended flow is collected again.
 * @param bands the current band of each SIM, for example "n78". Empty while not known. A failing
 *   flow gives no bands; the other values still show.
 * @param now the wall clock. Each state is stamped with the time it was worked out.
 */
class SurfaceProtectionSource(
    private val states: () -> Flow<ProtectionState>,
    scope: CoroutineScope,
    private val resume: ResumeSignal,
    private val bands: () -> Flow<Map<SimSlot, String>> = { flowOf(emptyMap()) },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val shared: Flow<SurfaceProtection> = flow {
        emit(UNKNOWN)
        resume.runOnEachEvent {
            try {
                // invoke() reads the constructor input: a bare states() calls the public function below.
                val bandFlow = bands.invoke().catch { emit(emptyMap()) }.onStart { emit(emptyMap()) }
                combine(states.invoke(), bandFlow) { state, known -> map(state, known, now()) }.collect { emit(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The protection state cannot be read. The tile shows not known.", e)
            }
            // The flow ended or failed: its last value is old now.
            emit(UNKNOWN)
        }
    }
        .distinctUntilChanged()
        .shareIn(scope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), replay = 1)

    /** The surface state: the current value first, then each change. */
    fun states(): Flow<SurfaceProtection> = shared

    companion object {
        private const val TAG: String = "SurfaceState"

        /** How long the shared collection runs after the last collector stopped. */
        const val STOP_TIMEOUT_MS: Long = 5_000L

        /**
         * The state when nothing is known: no shape and no level, so nothing reads as safe.
         */
        val UNKNOWN: SurfaceProtection = SurfaceProtection(
            shape = SurfaceShape.UNKNOWN,
            verdict = null,
            level = null,
            tier = null,
            lockdown = false,
            monitoring = null,
            health = null,
            subtitle = SurfaceSubtitle.LEVEL_AND_TIER,
            sims = emptyList(),
        )

        /** [state] in the surface types, or [UNKNOWN] when the surface types refuse it. */
        fun map(
            state: ProtectionState,
            bands: Map<SimSlot, String> = emptyMap(),
            checkedAtMillis: Long? = null,
        ): SurfaceProtection = try {
            SurfaceProtection(
                shape = when (state.shape) {
                    VerdictShape.CIRCLE -> SurfaceShape.CIRCLE
                    VerdictShape.TRIANGLE -> SurfaceShape.TRIANGLE
                    VerdictShape.BURST -> SurfaceShape.BURST
                    VerdictShape.UNKNOWN -> SurfaceShape.UNKNOWN
                },
                verdict = state.verdict,
                level = state.level,
                tier = state.tier,
                lockdown = state.lockdown,
                monitoring = state.monitoring,
                health = state.health,
                subtitle = when (state.subtitle) {
                    ProtectionSubtitle.MONITORING_OFF -> SurfaceSubtitle.MONITORING_OFF
                    ProtectionSubtitle.LOCKDOWN_ON -> SurfaceSubtitle.LOCKDOWN_ON
                    ProtectionSubtitle.LEVEL_AND_TIER -> SurfaceSubtitle.LEVEL_AND_TIER
                },
                sims = state.sims.asSequence()
                    .filterNot { it.sim.isDevice }
                    .distinctBy { it.sim }
                    .map { row -> SurfaceSim(row.sim, row.netType.knownOrNull(), row.verdict, bands[row.sim]) }
                    .toList(),
                checkedAtMillis = checkedAtMillis,
            )
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The protection state does not fit the tile. The tile shows not known.", e)
            UNKNOWN
        }

        /**
         * The status of each present SIM, with the network type of [netTypes] (null when not
         * known). SIMs that are not present, and the device slot, are left out.
         */
        fun simStatuses(slots: List<SimInfo>, netTypes: Map<SimSlot, NetType>): List<SimStatus> =
            slots.asSequence()
                .filter { it.present && !it.slot.isDevice }
                .distinctBy { it.slot }
                .map { info ->
                    val netType = netTypes[info.slot].knownOrNull()
                    // The aggregator reads only the slot and the network type of a SIM status.
                    SimStatus(sim = info.slot, netType = netType, encrypted = null, inService = false)
                }
                .toList()

        /**
         * The last known network type of each SIM, from the network type events of [bus]. A
         * voice-only change and an unspecified type are skipped. At most [MAX_SIMS] SIMs are kept.
         */
        fun netTypes(bus: EventBus): Flow<Map<SimSlot, NetType>> =
            bus.events(EventFilter(types = setOf(EventType.NET_TYPE_CHANGED)))
                .runningFold(emptyMap<SimSlot, NetType>()) { known, event ->
                    val change = event.net_type_changed
                    val type = change?.to_net_type
                    when {
                        change == null || type == null || type == NetType.NET_TYPE_UNSPECIFIED -> known
                        change.domain == NetTypeChanged.Domain.DOMAIN_VOICE -> known
                        event.sim < 0 -> known
                        SimSlot(event.sim) !in known && known.size >= MAX_SIMS -> known
                        else -> known + (SimSlot(event.sim) to type)
                    }
                }
                .distinctUntilChanged()

        /**
         * The band of the serving cell of each SIM, from the cell events of [bus]. A cell that is
         * not serving, a blank band and a satellite cell are skipped. At most [MAX_SIMS] SIMs are kept.
         */
        fun servingBands(bus: EventBus): Flow<Map<SimSlot, String>> =
            bus.events(EventFilter(types = setOf(EventType.CELL_OBSERVED)))
                .runningFold(emptyMap<SimSlot, String>()) { known, event ->
                    val observed = event.cell_observed
                    val cell = observed?.cell
                    val band = cell?.band?.trim().orEmpty()
                    when {
                        observed == null || cell == null || !observed.serving -> known
                        cell.ntn || band.isEmpty() || event.sim < 0 -> known
                        SimSlot(event.sim) !in known && known.size >= MAX_SIMS -> known
                        else -> known + (SimSlot(event.sim) to band)
                    }
                }
                .distinctUntilChanged()

        /** [slots] joined with [netTypes], starting with no network type known. */
        fun sims(slots: Flow<List<SimInfo>>, netTypes: Flow<Map<SimSlot, NetType>>): Flow<List<SimStatus>> =
            combine(slots, netTypes.onStart { emit(emptyMap()) }) { list, types -> simStatuses(list, types) }
                .distinctUntilChanged()

        private const val MAX_SIMS: Int = 8

        private fun NetType?.knownOrNull(): NetType? = this?.takeIf { it != NetType.NET_TYPE_UNSPECIFIED }
    }
}
