package dev.nightjar.mast.app.wiring.policy3

import dev.nightjar.mast.enforcement.watchdog.BridgeWatchdog
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry as AppCapabilityRegistry
import kotlinx.coroutines.flow.combine
import dev.nightjar.mast.enforcement.watchdog.BridgeLinkState
import dev.nightjar.mast.enforcement.journal.JournalStartupResolver
import dev.nightjar.mast.enforcement.runtime.HookDependentAction
import dev.nightjar.mast.enforcement.actions.root_toggle.HeldBackQuery
import dev.nightjar.mast.enforcement.actions.root_toggle.OwnConditionAction
import dev.nightjar.mast.policy.reconcile.diff.DriftKey
import dev.nightjar.mast.policy.reconcile.diff.UserChangeLedger
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import dev.nightjar.mast.ui.protect.state.hold.ShieldHoldSource
import dev.nightjar.mast.ui.protect.state.hold.ShieldHold
import dev.nightjar.mast.policy.reconcile.diff.RefusalCause
import android.content.Context
import android.os.Build
import dagger.Module
import dev.nightjar.mast.core.api.service.dispatch.DefaultDispatcher
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.debughooks.BuildValueOverride
import dev.nightjar.mast.app.wiring.debughooks.DebugHooks
import dev.nightjar.mast.app.wiring.enforcement.PolicyEnforcementPause
import dev.nightjar.mast.app.wiring.policy.DaoPolicyStateStore
import dev.nightjar.mast.app.wiring.policy.PolicySimSlots
import dev.nightjar.mast.app.wiring.policy5.SimBindingCoordinator
import dev.nightjar.mast.app.wiring.policy5.SimLaneRunner
import dev.nightjar.mast.app.wiring.policy5.SimSafeBusTriggerSource
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.service.control.DriftReport
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.enforcement.actions.disable_log_upload.DisableLogUploadAction
import dev.nightjar.mast.enforcement.restore.RestoreEverything
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.policy.merge.PolicyMergeInputsSource
import dev.nightjar.mast.policy.merge.PresetSource
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.reconcile.diff.DesiredEncoder
import dev.nightjar.mast.policy.reconcile.diff.DiffReconciler
import dev.nightjar.mast.policy.reconcile.diff.DriftLedger
import dev.nightjar.mast.policy.reconcile.diff.FileDriftStateStore
import dev.nightjar.mast.policy.reconcile.diff.PlanExecutor
import dev.nightjar.mast.policy.reconcile.diff.ReconcilerService
import dev.nightjar.mast.policy.reconcile.schedule.BootTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.BusTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.FileBuildMarkerStore
import dev.nightjar.mast.policy.reconcile.schedule.OtaTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileScheduler
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerHub
import dev.nightjar.mast.policy.reconcile.schedule.SimRoster
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import dev.nightjar.mast.policy.sim.SimPolicyBinder
import dev.nightjar.mast.policy.triggers.core.TriggerRuntime
import dev.nightjar.mast.policy.triggers.place.AndroidPlaceProximitySource
import dev.nightjar.mast.policy.triggers.place.AndroidPlacePermission
import dev.nightjar.mast.policy.triggers.place.FilePlaceStore
import dev.nightjar.mast.policy.triggers.place.PlaceTrigger
import dev.nightjar.mast.policy.triggers.schedule.FileScheduleStore
import dev.nightjar.mast.policy.triggers.schedule.ScheduleTrigger
import dev.nightjar.mast.store.api.PolicyDao
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.io.File
import java.time.ZoneId
import java.util.Optional
import javax.inject.Provider
import javax.inject.Qualifier
import javax.inject.Singleton

/** The health registry that the policy runtime reports to. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class PolicyHealth

/**
 * Wires the reconciler, its trigger sources, the schedule trigger and the place trigger.
 *
 * - Plans run only through the enforcement runtime ([RuntimePlanExecutor]).
 * - Desired values are encoded by each action's own mechanism encoding ([CatalogDesiredEncoder]).
 *   An action without one is never planned: no bytes are guessed. An action adds its encoding
 *   with `@IntoMap @StringKey(<action ID>)`.
 * - Drift holds are kept in the no-backup folder and go into the merge as safety holds
 *   ([DesiredStateRefresher]).
 * - While restore everything holds the protection paused ([PolicyEnforcementPause]), nothing is
 *   planned.
 * - The schedule and place files are in the no-backup folder. Place fixes never leave the phone.
 * - At app start a task loads the drift holds, starts the trigger sources and the refresher.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class PolicyReconcileWiringModule {
    /** The mechanism encodings, by action ID. Every action with a desired value adds one. */
    @Multibinds
    abstract fun mechanismEncodings(): Map<String, MechanismEncoding>

    companion object {
        private const val DIR = "policy"
        private const val DRIFT_FILE = "drift-holds.json"
        private const val SCHEDULE_FILE = "schedules.json"
        private const val PLACES_FILE = "places.json"
        private const val BUILD_FILE = "build-marker.json"

        /** Stands in while no feature catalogue is bound: level schedules then wait. */
        private val NO_DESCRIPTORS = object : FeatureDescriptorSource {
            override suspend fun descriptors(): List<FeatureDescriptor> = emptyList()
        }

        /**
         * The file [name] in the policy folder. The folder is under the same path as
         * noBackupFilesDir, but only the path is built: noBackupFilesDir creates the folder on disk,
         * and these providers can run on the main thread. Each store creates the folder on its
         * first write, on its I/O dispatcher.
         */
        private fun file(context: Context, name: String): File =
            File(File(File(context.dataDir, NO_BACKUP_DIR), DIR), name)

        private const val NO_BACKUP_DIR: String = "no_backup"

        @Provides
        @IntoMap
        @StringKey(DisableLogUploadAction.ID)
        fun logUploadEncoding(): MechanismEncoding = MechanismEncoding { DisableLogUploadAction.encode(it) }

        @Provides
        @Singleton
        fun desiredEncoder(encodings: Map<String, @JvmSuppressWildcards MechanismEncoding>): DesiredEncoder =
            CatalogDesiredEncoder(encodings)

        /** The runtime is looked up at the first plan, so building the reconciler never builds it. */
        @Provides
        @Singleton
        fun planExecutor(runtime: Provider<EnforcementRuntime>, restore: Provider<RestoreEverything>): PlanExecutor =
            RuntimePlanExecutor(
                execute = { request -> runtime.get().execute(request) },
                // A switch-off goes through the journal revert of the setting, as Restore everything does.
                revert = { featureId, actionId, sim, trigger -> restore.get().revertSetting(featureId, actionId, sim, trigger) },
            )

        @Provides
        @Singleton
        fun driftLedger(@ApplicationContext context: Context): DriftLedger =
            DriftLedger(FileDriftStateStore(file(context, DRIFT_FILE), Dispatchers.IO))

        /**
         * The drift holds for the toggle actions: a held-back feature holds nothing in the phone
         * process. It reads the published holds, so it never blocks; the reconciler loads the ledger
         * at the start of each pass, before any action is read.
         */
        @Provides
        @Singleton
        fun heldBackQuery(ledger: DriftLedger): HeldBackQuery =
            HeldBackQuery { featureId, sim -> DriftKey(featureId, sim) in ledger.holds.value }

        @Provides
        @Singleton
        @PolicyHealth
        fun policyHealth(registry: HealthRegistry): HealthRegistry = registry

        /** The features that the user changed. The policy engine marks them and the reconciler reads them. */
        @Provides
        @Singleton
        fun userChangeLedger(@PolicySimSlots slots: List<SimSlot>): UserChangeLedger = UserChangeLedger { slots }

        @Provides
        @Singleton
        @Suppress("LongParameterList")
        fun diffReconciler(
            actions: Set<@JvmSuppressWildcards ActionPlugin>,
            dao: PolicyDao,
            @PolicySimSlots slots: List<SimSlot>,
            journal: JournalStore,
            encoder: DesiredEncoder,
            executor: PlanExecutor,
            ledger: DriftLedger,
            @PolicyHealth health: HealthRegistry,
            bus: EventBus,
            clock: PolicyClock,
            pause: PolicyEnforcementPause,
            descriptors: Optional<FeatureDescriptorSource>,
            userChanges: UserChangeLedger,
            @DefaultDispatcher dispatcher: CoroutineDispatcher,
        ): DiffReconciler {
            val kinds = EnforcementFeatureFilter(descriptors.orElse(null))
            return DiffReconciler(
                actions = actions,
                // The same store view that the policy state repository writes.
                policy = DaoPolicyStateStore(dao, slots),
                journal = journal,
                encoder = encoder,
                executor = executor,
                ledger = ledger,
                health = health,
                bus = bus,
                clock = clock,
                paused = { pause.isPaused() },
                // A wanted protective feature without an action is logged and reported to health.
                isEnforcement = { featureId -> kinds.isEnforcement(featureId) },
                userChanges = userChanges,
                // The "not available" answer of such an action waits for its hook.
                isHookDependent = { it is HookDependentAction },
                dispatcher = dispatcher,
                // A value that the action changes for its own condition (trusted Wi-Fi) is no reset by the phone.
                isOwnCondition = { action, target -> (action as? OwnConditionAction)?.ownConditionChanged(target) == true },
                // A change that takes effect only at a modem start and that the modem undoes there is not written again.
                restartRequired = {
                    descriptors.orElse(null)?.descriptors()?.filter { it.restartRequired }?.map { it.id }?.toSet().orEmpty()
                },
            )
        }

        /**
         * The refused features for the Protect and modem screens. The reconciler is looked up at the
         * first collect. The flow emits at each change, so the screens need no timer.
         */
        @Provides
        @Singleton
        fun shieldHoldSource(reconciler: Provider<DiffReconciler>): ShieldHoldSource = object : ShieldHoldSource {
            override val holds: Flow<Map<String, ShieldHold>> = flow { emitAll(reconciler.get().heldFeatures) }
                .map { held -> held.mapValues { (_, cause) -> holdOf(cause) } }
        }

        @Provides
        @Singleton
        fun reconcileScheduler(
            @AppStartScope scope: CoroutineScope,
            binder: SimPolicyBinder,
            coordinator: SimBindingCoordinator,
            lanes: SimLaneRunner,
        ): ReconcileScheduler = ReconcileScheduler(
            scope,
            // The bound slots and the device, and also each present SIM slot: without the
            // privileged phone-state permission no card is ever bound, and a boot or timer pass
            // must still check the SIM slots.
            SimRoster { (binder.sims() + coordinator.presentSlots()).distinct() },
            lanes,
        )

        @Provides
        @Singleton
        fun reconcilerService(scheduler: ReconcileScheduler, reconciler: DiffReconciler): ReconcilerService =
            ReconcilerService(scheduler, reconciler)

        /**
         * The reconciler for the policy engine and the controls. The service is looked up at the
         * first call, so that building the service never builds the whole
         * reconciler graph.
         */
        @Provides
        @Singleton
        fun reconcilerApi(service: Provider<ReconcilerService>): ReconcilerApi = object : ReconcilerApi {
            override fun requestRun(reason: ReconcileReason) = service.get().requestRun(reason)

            override fun drift(): Flow<DriftReport> = service.get().drift()
        }

        @Provides
        @IntoSet
        fun bootSource(): ReconcileTriggerSource = BootTriggerSource()

        /** The journal resolver finished its first pass: the changes that waited for it run now. */
        @Provides
        @IntoSet
        fun journalReadySource(resolver: Provider<JournalStartupResolver>): ReconcileTriggerSource =
            ReadinessTriggerSource("journal_ready", flow { emitAll(resolver.get().firstPassDone) })

        /** The bridge link is up again: the changes that the frozen link refused run now. */
        @Provides
        @IntoSet
        fun bridgeLinkReadySource(watchdog: Provider<BridgeWatchdog>): ReconcileTriggerSource =
            ReadinessTriggerSource(
                "bridge_link_ready",
                flow { emitAll(watchdog.get().state.map { it is BridgeLinkState.Connected }) },
            )

        @Provides
        @IntoSet
        fun busSource(bus: EventBus): ReconcileTriggerSource = SimSafeBusTriggerSource(BusTriggerSource(bus))

        /**
         * The install level or a capability changed, for example when the backend probe ends after start: a
         * change that the policy refused while the availability was not known runs now.
         */
        @Provides
        @IntoSet
        fun capabilityChangeSource(
            registry: Provider<AppCapabilityRegistry>,
            reconciler: Provider<DiffReconciler>,
        ): ReconcileTriggerSource =
            CapabilityChangeTriggerSource(
                state = flow {
                    val capabilities = registry.get()
                    // Only the install levels and the status of each capability count. A probe again with the same
                    // result gives an equal value (its times and reason texts are left out), so it asks for no pass.
                    emitAll(
                        combine(capabilities.installLevels, capabilities.availability) { levels, map ->
                            CapabilityChangeTriggerSource.contentOf(levels, map.mapValues { (_, availability) -> availability.status })
                        },
                    )
                },
                // A pass runs only for a capability that a skipped or held feature waits for.
                waitedFor = { reconciler.get().capabilitiesWaitedFor() },
            )

        @Provides
        @IntoSet
        fun otaSource(
            @ApplicationContext context: Context,
            bus: EventBus,
            buildOverride: Optional<BuildValueOverride>,
        ): ReconcileTriggerSource {
            // Debug builds only: the update tests can give a fake fingerprint and modem build ID.
            val override = buildOverride.orElse(null)
            return OtaTriggerSource(
                fingerprint = { override?.fingerprint(Build.FINGERPRINT) ?: Build.FINGERPRINT },
                markers = FileBuildMarkerStore(file(context, BUILD_FILE), Dispatchers.IO),
                bus = DebugHooks.buildOverrideBus(bus, override),
            )
        }

        @Provides
        @Singleton
        fun scheduleStore(@ApplicationContext context: Context): FileScheduleStore =
            FileScheduleStore(file(context, SCHEDULE_FILE), Dispatchers.IO)

        @Provides
        @Singleton
        fun placeStore(@ApplicationContext context: Context): FilePlaceStore =
            FilePlaceStore(file(context, PLACES_FILE), Dispatchers.IO)

        @Provides
        @IntoSet
        fun scheduleTrigger(
            @ApplicationContext context: Context,
            store: FileScheduleStore,
            descriptors: Optional<FeatureDescriptorSource>,
            clock: PolicyClock,
        ): Trigger = ScheduleTrigger(
            source = store,
            descriptors = descriptors.orElse(NO_DESCRIPTORS),
            clock = clock,
            zones = { ZoneId.systemDefault() },
            alarms = AndroidScheduleAlarms(context),
        )

        @Provides
        @IntoSet
        fun placeTrigger(
            @ApplicationContext context: Context,
            store: FilePlaceStore,
            descriptors: Optional<FeatureDescriptorSource>,
            @PolicyHealth health: HealthRegistry,
        ): Trigger = PlaceTrigger(
            places = store,
            proximity = AndroidPlaceProximitySource(context),
            permission = AndroidPlacePermission(context),
            descriptors = descriptors.orElse(NO_DESCRIPTORS),
            health = health,
        )

        @Provides
        @Singleton
        @Suppress("LongParameterList")
        fun desiredStateRefresher(
            presets: PresetSource,
            inputs: PolicyMergeInputsSource,
            repository: PolicyStateRepository,
            ledger: DriftLedger,
        ): DesiredStateRefresher = DesiredStateRefresher(
            presets = presets,
            inputs = inputs,
            repository = repository,
            holds = ledger::safetyHolds,
        )

        /**
         * Loads the drift holds, then starts the trigger sources and the refresher. The graph is
         * taken as [Provider]s, so it is built in [AppStartTask.start].
         */
        @Provides
        @IntoSet
        @Suppress("LongParameterList")
        fun reconcileTask(
            ledger: Provider<DriftLedger>,
            hub: Provider<ReconcileTriggerHub>,
            scheduler: Provider<ReconcileScheduler>,
            refresher: Provider<DesiredStateRefresher>,
            overrides: Provider<ShieldOverrideStore>,
            triggers: Provider<TriggerRuntime>,
            registry: Provider<CapabilityRegistry>,
            @AppStartScope scope: CoroutineScope,
        ): AppStartTask = object : AppStartTask {
            override val name: String = "policy_reconcile"
            override val order: Int = AppStartOrder.DEFAULT
            override fun start() {
                scope.launch {
                    ledger.get().load()
                    hub.get().start(this, scheduler.get())
                    val changes: Flow<Any?> = merge(
                        overrides.get().overrides,
                        triggers.get().snapshot.map { it.overlays },
                        ledger.get().holds,
                        registry.get().availability,
                    )
                    refresher.get().start(this, changes)
                }
            }
        }
    }
}

/** The screen hold of a refusal cause. Exhaustive: a new cause must choose its line here. */
internal fun holdOf(cause: RefusalCause): ShieldHold = when (cause) {
    RefusalCause.HOOK_NOT_LINKED -> ShieldHold.WAITING_FOR_HOOK
    RefusalCause.LOOP_GUARD -> ShieldHold.PAUSED_BY_GUARD
    RefusalCause.CAPABILITY_MISSING -> ShieldHold.NOT_READY
    RefusalCause.UNSUPPORTED, RefusalCause.NOT_PERMITTED -> ShieldHold.UNSUPPORTED
    RefusalCause.NOT_READY, RefusalCause.VALUE_MOVED, RefusalCause.APPLY_FAILED, RefusalCause.CHECK_ERROR ->
        ShieldHold.NOT_READY
    RefusalCause.MODEM_RESTORES_VALUE -> ShieldHold.MODEM_RESTORES
}
