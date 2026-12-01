package dev.nightjar.mast.app.wiring.towers

import android.os.Looper
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.recorder.SimIdTable
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.correlation.group.ServingFixSource
import dev.nightjar.mast.enforcement.actions.support.ReactiveTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.triggers.untrusted.UntrustedTowerTrigger
import dev.nightjar.mast.recorder.location.LocationSampler
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.ui.map.tower.TowerTrustOverrides
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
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
    fun towerTrustOverrides(towers: TowerDao): TowerTrustOverrides = StoreTowerTrustOverrides(towers)

    /**
     * The towers that the user marked as untrusted, read from the `towers` table. A read that fails
     * keeps the marks of the last read, so a failure never ends an avoidance by itself.
     */
    @Provides
    @Singleton
    fun untrustedTowerMarks(towers: TowerDao, @AppStartScope scope: CoroutineScope): UntrustedTowerMarks =
        UntrustedTowerMarks(
            towers.observeUserUntrusted()
                .map { UntrustedTowerMarks.marksOf(it) }
                .catch { NjLog.w(TAG, "The untrusted tower marks cannot be read. The last marks stay.", it) }
                .stateIn(scope, SharingStarted.Eagerly, emptyList()),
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
