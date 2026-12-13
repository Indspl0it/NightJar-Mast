package dev.nightjar.mast.app.wiring.policy2

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.shields.FileOverridePersistence
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import dev.nightjar.mast.policy.triggers.core.FileOverlayStore
import dev.nightjar.mast.policy.triggers.core.OverlayStore
import dev.nightjar.mast.policy.triggers.core.TriggerRuntime
import dev.nightjar.mast.policy.triggers.incident.IncidentOverlays
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Feeds the shield overrides and the trigger overlays into the policy engine.
 *
 * - The override store and the overlay store keep their files in the no-backup folder, so they
 *   never leave the phone in a backup.
 * - The trigger runtime runs every bound [Trigger]. The set can be empty.
 * - [PolicyMergeLayer] adds both to the merge inputs that the policy engine wiring builds.
 * - A change of either asks the reconciler for a pass through [LayerChangeTriggerSource].
 * - At app start a task reads the stored overrides and starts the trigger runtime.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class PolicyLayersWiringModule {

    /** The triggers of the app. Empty until a module contributes one. */
    @Multibinds
    abstract fun triggers(): Set<Trigger>

    /** Declares the optional layer that the policy engine wiring reads. This module binds it. */
    @BindsOptionalOf
    abstract fun mergeLayer(): PolicyMergeLayer

    companion object {
        /** The folder of the policy layer files, in the no-backup folder. */
        private const val DIR = "policy"
        private const val NO_BACKUP_DIR = "no_backup"

        /**
         * The policy folder under the same path as noBackupFilesDir. Only the path is built:
         * noBackupFilesDir creates the folder on disk, and these providers can run on the main
         * thread. Each store creates the folder on its first write, on its I/O dispatcher.
         */
        private fun noBackupFolder(context: Context): File = File(File(context.dataDir, NO_BACKUP_DIR), DIR)
        private const val OVERRIDES_FILE = "shield-overrides.json"
        private const val OVERLAYS_FILE = "trigger-overlays.json"

        @Provides
        @Singleton
        fun shieldOverrideStore(@ApplicationContext context: Context): ShieldOverrideStore =
            ShieldOverrideStore(
                FileOverridePersistence(File(noBackupFolder(context), OVERRIDES_FILE), Dispatchers.IO),
            )

        @Provides
        @Singleton
        fun overlayStore(@ApplicationContext context: Context): OverlayStore =
            FileOverlayStore(File(noBackupFolder(context), OVERLAYS_FILE), Dispatchers.IO)

        /** One runtime for the app, so the merge, the shield screen and the start task share its state. */
        @Provides
        @Singleton
        fun triggerRuntime(
            triggers: Set<@JvmSuppressWildcards Trigger>,
            clock: PolicyClock,
            store: OverlayStore,
        ): TriggerRuntime = TriggerRuntime(triggers, clock, store)

        @Provides
        @Singleton
        fun mergeLayer(
            store: ShieldOverrideStore,
            runtime: TriggerRuntime,
            incidents: IncidentOverlays,
            descriptors: FeatureDescriptorSource,
        ): PolicyMergeLayer = ShieldTriggerMergeLayer(
            store = store,
            // A feature that is not per SIM has one override for the whole phone.
            wholePhone = { descriptors.descriptors().filterNot { it.perSim }.mapTo(HashSet()) { it.id } },
            overlaysAt = { nowMs -> runtime.overlaysAt(nowMs) + incidents.overlaysAt(nowMs) },
        )

        @Provides
        @IntoSet
        fun layerChangeSource(store: ShieldOverrideStore, runtime: TriggerRuntime): ReconcileTriggerSource =
            LayerChangeTriggerSource(store.overrides, runtime.snapshot.map { it.overlays })

        /**
         * Reads the stored overrides and starts the trigger runtime. The stores are taken as a
         * [Provider], so they are built in [AppStartTask.start].
         */
        @Provides
        @IntoSet
        fun policyLayersTask(
            store: Provider<ShieldOverrideStore>,
            runtime: Provider<TriggerRuntime>,
            @AppStartScope scope: CoroutineScope,
        ): AppStartTask = object : AppStartTask {
            override val name: String = "policy_layers"
            override val order: Int = AppStartOrder.DEFAULT

            override fun start() {
                scope.launch { store.get().load() }
                runtime.get().start(scope)
            }
        }
    }
}
