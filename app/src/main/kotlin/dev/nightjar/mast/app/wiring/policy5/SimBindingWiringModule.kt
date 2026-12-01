package dev.nightjar.mast.app.wiring.policy5

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.policy3.DesiredStateRefresher
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.dal.api.provider.SimProvider
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.reconcile.diff.DiffReconciler
import dev.nightjar.mast.policy.reconcile.diff.UserPassOutcomes
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import dev.nightjar.mast.policy.sim.FileSimBindingPersistence
import dev.nightjar.mast.policy.sim.SimPolicyBinder
import dev.nightjar.mast.policy.triggers.incident.IncidentOverlays
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.File
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Wires the SIM policy binder, the SIM lanes and the reactive incident overlays.
 *
 * - [SimPolicyBinder] keys the policy to the card. It is the SIM roster of the reconcile scheduler
 *   (the policy reconcile wiring takes it), so a request without a SIM checks only bound slots
 *   and the device lane.
 * - [SimBindingCoordinator] follows the SIM slots, runs each binding change and its merge under
 *   one lock, and is the SIM-change trigger source. It also forwards the binder's own requests,
 *   so the binder is not added as a second source (its request channel has one reader).
 * - [SimLaneRunner] is the runner of the scheduler and of Lockdown: one lock per SIM, and no pass
 *   for a slot that is not settled.
 * - [IncidentOverlays] is one instance for the app. Its overlays go into the merge inputs (the
 *   policy layers wiring adds them), and [IncidentOverlayFollower] merges again when they change.
 * - The binding file is in the no-backup folder. It holds keyed hashes only.
 */
@Module
@InstallIn(SingletonComponent::class)
object SimBindingWiringModule {
    private const val NO_BACKUP_DIR: String = "no_backup"
    private const val DIR: String = "policy"
    private const val BINDING_FILE: String = "sim-bindings.json"

    /** Only the path is built here. The persistence makes the folder at its first write, off the main thread. */
    private fun bindingFile(context: Context): File =
        File(File(File(context.dataDir, NO_BACKUP_DIR), DIR), BINDING_FILE)

    @Provides
    @Singleton
    fun incidentOverlays(): IncidentOverlays = IncidentOverlays()

    @Provides
    @Singleton
    fun simPolicyBinder(
        @ApplicationContext context: Context,
        sims: SimProvider,
        repository: PolicyStateRepository,
        overrides: ShieldOverrideStore,
        clock: PolicyClock,
    ): SimPolicyBinder = SimPolicyBinder(
        slots = sims.slots,
        repository = repository,
        overrides = overrides,
        persistence = FileSimBindingPersistence(bindingFile(context), Dispatchers.IO),
        clock = clock,
    )

    /** The refresher is looked up at the first change, so building the coordinator never builds it. */
    @Provides
    @Singleton
    fun simBindingCoordinator(
        binder: SimPolicyBinder,
        sims: SimProvider,
        refresher: Provider<DesiredStateRefresher>,
    ): SimBindingCoordinator = SimBindingCoordinator(
        binder = binder,
        physical = { sims.slots.value },
        refresh = { refresher.get().refresh() },
    )

    @Provides
    @IntoSet
    fun simBindingSource(coordinator: SimBindingCoordinator): ReconcileTriggerSource = coordinator

    @Provides
    @Singleton
    fun simLaneRunner(
        reconciler: DiffReconciler,
        coordinator: SimBindingCoordinator,
        outcomes: UserPassOutcomes,
    ): SimLaneRunner = SimLaneRunner(
        // The report of each pass goes to the outcome holder, so Protect shows what the pass did.
        reconcile = { sim, causes -> reconciler.reconcile(sim, causes).also { outcomes.record(it) } },
        mayPlan = coordinator::mayPlan,
    )

    /**
     * Follows the SIM slots and the incident overlays. The graph is taken as [Provider]s, so it is
     * built in [AppStartTask.start].
     */
    @Provides
    @IntoSet
    fun simBindingTask(
        coordinator: Provider<SimBindingCoordinator>,
        sims: Provider<SimProvider>,
        overlays: Provider<IncidentOverlays>,
        refresher: Provider<DesiredStateRefresher>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "policy_sim_binding"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            coordinator.get().follow(scope, sims.get().slots)
            IncidentOverlayFollower(overlays.get()) { refresher.get().refresh() }.start(scope)
        }
    }
}
