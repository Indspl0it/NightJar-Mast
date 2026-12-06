package dev.nightjar.mast.app.wiring.towers

import android.content.Context
import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.alerts.R as AlertsR
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.alerts.system.SelfAlertGate
import dev.nightjar.mast.app.wiring.baseline.AreaPositionHolder
import dev.nightjar.mast.app.wiring.baseline.ServingTower
import dev.nightjar.mast.app.wiring.baseline.SimSlotHashes
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.store.TowerStateStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellAvoidAction
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellAvoidFeatures
import dev.nightjar.mast.enforcement.restore.AppBlockRelease
import dev.nightjar.mast.policy.autoblock.AppliedBlockProbe
import dev.nightjar.mast.policy.autoblock.AutoBlockCoordinator
import dev.nightjar.mast.policy.autoblock.AutoBlockLedger
import dev.nightjar.mast.policy.autoblock.AutoBlockNotices
import dev.nightjar.mast.policy.autoblock.FileAutoBlockLedger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import java.io.File
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the automatic tower block: a tower that the app marked as untrusted from evidence is
 * blocked through the cell avoid action, and the block follows the registration events of each SIM.
 *
 * - The coordinator ([AutoBlockCoordinator]) decides which tower the app blocks, lifts the block when
 *   no other tower has service, and keeps its state in a file in the no-backup folder.
 * - [UntrustedTowerMarks] gives the active block to the one cell avoid action, after the user's own
 *   marks. The one apply path skips a change during a call, and the reconciler runs when the call ends.
 * - Restore everything releases the app blocks first ([AppBlockRelease]).
 * - Nothing here runs on a timer.
 */
@Module
@InstallIn(SingletonComponent::class)
object AutoBlockWiringModule {
    private const val TAG = "NightJarAutoBlock"
    private const val FILE_NAME = "auto-block.json"

    /** After the recorder and the tower state task, before the reconciler (default order) reads the blocks. */
    private const val ORDER: Int = AppStartOrder.RECORDER + 70

    @Provides
    @Singleton
    fun autoBlockLedger(@ApplicationContext context: Context): AutoBlockLedger =
        FileAutoBlockLedger(File(context.noBackupFilesDir, FILE_NAME), Dispatchers.IO)

    @Provides
    @Singleton
    fun autoBlockNotices(
        @ApplicationContext context: Context,
        sink: Provider<NoticeSink>,
        gate: SelfAlertGate,
    ): AutoBlockNotices = AutoBlockNotifier(context, sink.get(), AlertsR.drawable.nj_alert_small_icon, gate)

    /** Reads whether the cell avoid action holds a block on a SIM. A read that fails is unknown. */
    @Provides
    @Singleton
    fun appliedBlockProbe(actions: Provider<Set<@JvmSuppressWildcards ActionPlugin>>): AppliedBlockProbe =
        AppliedBlockProbe { sim ->
            val action = actions.get().firstOrNull { it.meta.id == CellAvoidFeatures.AVOID_SUSPECT_CELL_ID }
                ?: return@AppliedBlockProbe null
            try {
                val state = action.observe(Target(CellAvoidFeatures.AVOID_SUSPECT_CELL_ID, sim))
                if (!state.known) null else state.value == CellAvoidAction.ON
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The block state of a SIM cannot be read.", e)
                null
            }
        }

    @Provides
    @Singleton
    fun autoBlockCoordinator(
        bus: EventBus,
        states: TowerStateStore,
        user: UserUntrustedMarks,
        position: AreaPositionHolder,
        hashes: SimSlotHashes,
        records: Provider<ContextRecords>,
        resume: ResumeSignal,
        ledger: AutoBlockLedger,
        notices: AutoBlockNotices,
        probe: AppliedBlockProbe,
    ): AutoBlockCoordinator = AutoBlockCoordinator(
        bus = bus,
        marks = states.observeMarks(),
        // The start value of the user marks is empty and says nothing. The coordinator gets the marks only
        // after the first real read, so it never plans with a set that hides a mark of the user.
        userMarked = flow {
            user.loaded.first { it }
            emitAll(user.marks.map { marks -> marks.mapTo(HashSet()) { it.cellKey } })
        },
        areas = areas(bus, position, hashes, records, resume),
        ledger = ledger,
        notices = notices,
        probe = probe,
    )

    /**
     * The area keys of the phone, now and at each event that can change them: a new position, a change
     * of the SIM rows, the app comes back, or a serving cell. Signals that come close together are merged.
     */
    private fun areas(
        bus: EventBus,
        position: AreaPositionHolder,
        hashes: SimSlotHashes,
        records: Provider<ContextRecords>,
        resume: ResumeSignal,
    ): Flow<List<AreaKey>> = merge(
        position.version.map { },
        hashes.slots.map { },
        resume.generation.map { },
        bus.events(EventFilter(types = setOf(EventType.CELL_OBSERVED))).map { },
    )
        .onStart { emit(Unit) }
        .conflate()
        .map {
            val now = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtimeNanos()
            val slots = hashes.slots.value?.keys.orEmpty().filter { it >= 0 }
            val towers = slots.mapNotNull { index ->
                val context = records.get().simContext(SimSlot(index), elapsed)
                val plmn = context?.servingPlmn
                val tac = context?.tac
                if (plmn != null && tac != null) ServingTower(plmn.toString(), tac) else null
            }
            AutoBlockAreas.compute(now, position.current(), towers)
        }
        .distinctUntilChanged()

    /** Restore everything ends the app blocks and records them, so they do not come back at once. */
    @Provides
    @Singleton
    fun appBlockRelease(coordinator: Provider<AutoBlockCoordinator>): AppBlockRelease =
        AppBlockRelease { coordinator.get().releaseAll() }

    /** Starts the coordinator at app start. It follows events only. */
    @Provides
    @IntoSet
    fun autoBlockTask(
        coordinator: Provider<AutoBlockCoordinator>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "auto_block"
        override val order: Int = ORDER

        override fun start() {
            coordinator.get().start(scope)
        }
    }
}
