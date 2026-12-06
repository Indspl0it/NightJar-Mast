package dev.nightjar.mast.app.wiring.towers

import android.os.Looper
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.readers.ReadTables
import dev.nightjar.mast.app.wiring.readers.reads
import dev.nightjar.mast.app.wiring.recorder.SimIdTable
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.TowerStateStore
import dev.nightjar.mast.core.api.store.TowerStore
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.correlation.group.ServingFixSource
import dev.nightjar.mast.dal.api.provider.SimProvider
import dev.nightjar.mast.enforcement.actions.support.ReactiveTriggerSource
import dev.nightjar.mast.policy.autoblock.AutoBlockCoordinator
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.triggers.untrusted.UntrustedTowerTrigger
import dev.nightjar.mast.recorder.location.LocationSampler
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.store.radio.TableChanges
import dev.nightjar.mast.ui.map.tower.TowerTrustOverrides
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Wires tower placement and trust from this phone's own history:
 * - the cell position step, which turns own fixes plus serving samples into cell and tower
 *   positions. It runs when a new own fix is stored (conflated) and
 *   at each app event (the app comes to the foreground, the phone unlocks, the bridge session comes
 *   up), never on a timer;
 * - the tower trust writer behind "Mark as trusted" and "Mark as untrusted";
 * - the recorder of the app's untrusted mark, which keeps a tower untrusted after Threat-level evidence
 *   until the user removes the mark;
 * - the untrusted tower marks, which start the cell avoidance of the marked tower and end it when the
 *   user removes the mark;
 * - the serving fixes of each cell, for the incident location of the correlator;
 * - [TowerFixRequester], one satellite fix when a new cell has no position and the newest fix is old.
 *
 * No external tower data is used, and nothing here makes a network request.
 */
@Module
@InstallIn(SingletonComponent::class)
object TowersWiringModule {
    private const val TAG = "NightJarTowers"

    /**
     * The tables that wake the recorder of the app's untrusted marks: the incident tables, and the
     * tower table, where the user's own mark lives. A mark that the user removes then brings the
     * app's mark back at once when the tower still has Threat evidence.
     */
    private val TOWER_STATE_TABLES: Set<String> = ReadTables.INCIDENT + "towers"

    @Provides
    @Singleton
    fun cellPositionEstimator(
        locations: LocationDao,
        samples: SampleDao,
        cells: CellDao,
        towers: TowerDao,
        simIds: SimIdTable,
        preferences: PreferenceStore,
    ): CellPositionEstimator = CellPositionEstimator(locations, samples, cells, towers, simIds::allIds, preferences)

    /**
     * Asks for one satellite fix when the serving cell changes to a cell without a position and the
     * newest stored fix is old. Built in [AppStartTask.start]; it runs nothing between cell changes.
     */
    @Provides
    @IntoSet
    fun towerFixTask(
        bus: Provider<EventBus>,
        cells: Provider<CellDao>,
        locations: Provider<LocationDao>,
        sampler: Provider<LocationSampler>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "tower_fix_requester"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            TowerFixRequester(
                bus = { bus.get() },
                cells = { cells.get() },
                lastFixMs = { TowerFixRequester.newestFixMs(locations.get()) },
                request = { sampler.get().requestFix() },
            ).start(scope)
        }
    }

    @Provides
    @Singleton
    fun towerTrustOverrides(towers: TowerDao, states: TowerStateStore): TowerTrustOverrides =
        StoreTowerTrustOverrides(towers, states)

    @Provides
    @Singleton
    fun towerStateRecorder(
        incidents: IncidentStore,
        states: TowerStateStore,
        towers: TowerStore,
        cells: CellStore,
    ): TowerStateRecorder = TowerStateRecorder(incidents, states, towers, cells, System::currentTimeMillis)

    /**
     * Stores the app's untrusted mark of a tower when the evidence reaches Threat level. It runs once at
     * start and again after each change of the incident tables or the tower table, never on a timer. A
     * run that fails is logged and the next change runs it again, so one failure never ends the task.
     */
    @Provides
    @IntoSet
    fun towerStateTask(
        recorder: Provider<TowerStateRecorder>,
        changes: Provider<TableChanges>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "tower_states"

        // After the incident store and the recorder are up.
        override val order: Int = AppStartOrder.RECORDER + 60

        override fun start() {
            scope.launch(Dispatchers.IO) {
                changes.get().reads(TOWER_STATE_TABLES) {
                    try {
                        recorder.get().record()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        NjLog.w(TAG, "The tower states cannot be stored; the next incident or tower change tries again.", e)
                        -1
                    }
                }.collect { }
            }
        }
    }

    /**
     * The towers that the user marked as untrusted, read from the `towers` table. A read that fails
     * keeps the marks of the last read, so a failure never ends an avoidance by itself. The start
     * value is empty and says nothing: [UserUntrustedMarks.loaded] turns true after the first real read,
     * and the blocks wait for it.
     */
    @Provides
    @Singleton
    fun userUntrustedMarks(towers: TowerDao, @AppStartScope scope: CoroutineScope): UserUntrustedMarks {
        val marks = MutableStateFlow(emptyList<UntrustedMark>())
        val loaded = MutableStateFlow(false)
        scope.launch {
            towers.observeUserUntrusted()
                .map { UntrustedTowerMarks.marksOf(it) }
                .catch {
                    NjLog.w(TAG, "The untrusted tower marks cannot be read. The last marks stay.", it)
                    // The flag turns true on a failed first read too, so the blocks do not wait for ever.
                    loaded.value = true
                }
                .collect {
                    // The marks are set before the flag turns true, so a reader of the flag sees real marks.
                    marks.value = it
                    loaded.value = true
                }
        }
        return UserUntrustedMarks(marks.asStateFlow(), loaded.asStateFlow())
    }

    /**
     * The operators of the SIMs, for the match between an app block and a SIM. The SIM list says which
     * SIMs are in the phone, so a SIM that is not there never holds a block while its operator is unknown.
     */
    @Provides
    @Singleton
    fun simOperators(records: Provider<ContextRecords>, sims: Provider<SimProvider>): SimOperators =
        ContextSimOperators(records) { sims.get().slots }

    /**
     * The blocks that avoid a tower: the user's marks first, then the automatic block of the app (see
     * the auto-block module). The blocks are held until the user's marks, the saved state of the
     * coordinator and the marks of the app are all read, so a block that was in force before the app
     * stopped is not ended by an empty start value.
     */
    @Provides
    @Singleton
    fun untrustedTowerMarks(
        user: UserUntrustedMarks,
        coordinator: AutoBlockCoordinator,
        operators: SimOperators,
    ): UntrustedTowerMarks = UntrustedTowerMarks(
        marks = user.marks,
        appBlock = coordinator.active,
        ready = combine(user.loaded, coordinator.loaded) { userRead, coordinatorRead -> userRead && coordinatorRead },
        operators = operators,
    )

    /** Names the marked cell for the cell avoidance. */
    @Provides
    @Singleton
    fun reactiveTriggerSource(marks: UntrustedTowerMarks): ReactiveTriggerSource = marks

    /** Sets "avoid suspect cell" to on while a tower is marked as untrusted. */
    @Provides
    @IntoSet
    fun untrustedTowerTrigger(marks: UntrustedTowerMarks): Trigger = UntrustedTowerTrigger(marks.hasMarks)

    @Provides
    @IntoSet
    fun untrustedMarkReconcileSource(marks: UntrustedTowerMarks): ReconcileTriggerSource =
        UntrustedMarkReconcileSource(marks)

    @Provides
    @Singleton
    fun servingFixSource(cells: Provider<CellDao>): ServingFixSource = SightingServingFixSource(
        read = { cellKey, fromMs, toMs -> cells.get().sightings(cellKey, fromMs, toMs) },
        io = Dispatchers.IO,
        wallMs = System::currentTimeMillis,
        onMainThread = { Looper.myLooper() == Looper.getMainLooper() },
    )

    @Provides
    @IntoSet
    fun cellPositionTask(
        estimator: Provider<CellPositionEstimator>,
        locations: Provider<LocationDao>,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "cell_positions"

        // After the recorder, which writes the samples and the fixes.
        override val order: Int = AppStartOrder.RECORDER + 50

        override fun start() {
            scope.launch(Dispatchers.IO) {
                val step = estimator.get()
                val run: suspend () -> Unit = {
                    try {
                        step.run(System.currentTimeMillis())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The fixes after the last stored one stay for the next run.
                        NjLog.w(TAG, "The cell position step failed; the next event runs it again.", e)
                    }
                }
                // The first value of the app events runs the step at start.
                launch { resume.generation.collect { run() } }
                // Each new own fix runs the step. Fixes that come during a run give one more run.
                locations.get().observeLatestFix().conflate().collect { run() }
            }
        }
    }
}
