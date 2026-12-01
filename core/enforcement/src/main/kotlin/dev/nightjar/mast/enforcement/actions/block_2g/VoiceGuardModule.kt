package dev.nightjar.mast.enforcement.actions.block_2g

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.root_toggle.RootToggleAction
import dev.nightjar.mast.enforcement.actions.root_toggle.RootToggleFeatures
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.actions.root_toggle.TwoGBlocked
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeController
import dev.nightjar.mast.enforcement.restore.RestoreEverything
import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import kotlinx.coroutines.CancellationException
import java.io.File
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the [VoiceGuard] of the block 2G action. Its VoLTE changes are journal transactions of
 * [VolteGuardAction], so Restore everything and the uninstall restore put VoLTE back. An IMS
 * registration runs the reconciler again, so the 2G change that waited for it goes on.
 */
@Module
@InstallIn(SingletonComponent::class)
object VoiceGuardModule {
    @Provides
    @Singleton
    fun volteGuardAction(
        toggles: RootTogglePort,
        networkTypes: Provider<NetworkTypeController>,
        enable2g: RootBinderEnable2gPort,
    ): VolteGuardAction = VolteGuardAction(
        toggles,
        RootToggleFeatures.IMS_VOLTE,
        // The controller depends on the voice guard, so it is read at the first use, not here.
        twoG = TwoGBlocked { slot -> TwoGBlocked.of(networkTypes.get(), enable2g).blocked(slot) },
    )

    @Provides
    @IntoSet
    fun volteGuardPlugin(action: VolteGuardAction): ActionPlugin = action

    @Provides
    @Singleton
    fun voiceGuard(
        action: VolteGuardAction,
        runtime: Provider<EnforcementRuntime>,
        restore: Provider<RestoreEverything>,
        actions: Provider<Set<@JvmSuppressWildcards ActionPlugin>>,
        reconciler: Provider<ReconcilerApi>,
    ): VoiceGuard = VoiceGuard(
        volte = JournaledVolteSwitch(action, runtime, volteRestore(restore)),
        onReady = { reconciler.get().requestRun(ReconcileReason.POLICY_CHANGED) },
        heldOff = userVolteOff(actions),
    )

    /**
     * Puts back the open VoLTE changes of the guard on a SIM slot. True when none is left open.
     *
     * The guard calls it from the revert of the 2G block, and that revert can run inside Restore
     * everything or the service-lost put-back, which hold the restore run lock. So it uses the
     * put-back without the run lock; the VoLTE setting lock still keeps it apart from any other
     * change of VoLTE. A journal that cannot be read gives false, so the guard does not mark the
     * slot clean and the next restore reads the journal again.
     */
    internal fun volteRestore(restore: Provider<RestoreEverything>): suspend (Int) -> Boolean = { slot ->
        restore.get().restoreSimInRevert(SimSlot(slot), setOf(VolteGuardAction.MECHANISM))
            ?.all { it.status.succeeded }
            ?: false
    }

    /**
     * True while the "VoLTE and Wi-Fi calling" feature enforces its first configuration (VoLTE off)
     * on the SIM. The guard never fights that setting.
     */
    @Suppress("TooGenericExceptionCaught")
    internal fun userVolteOff(actions: Provider<Set<ActionPlugin>>): VolteHeldOff = VolteHeldOff { slot ->
        val kill = actions.get().firstOrNull { it.featureId == RootToggleFeatures.VOLTE_VOWIFI_ID }
        try {
            kill?.observe(VolteKillTarget.of(slot))?.value == RootToggleAction.valueText(1)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * The file of the first version of the guard, which kept the old VoLTE value outside the journal.
     * Its change goes into the journal, so Restore everything puts the old value back.
     */
    @Provides
    @Singleton
    fun legacyVoiceMemory(
        @ApplicationContext context: Context,
        toggles: RootTogglePort,
        journal: JournalStore,
        runtime: Provider<EnforcementRuntime>,
        action: VolteGuardAction,
        clock: Clock,
        log: AndroidEnforcementLog,
    ): LegacyVoiceMemory = LegacyVoiceMemory(
        file = File(File(context.dataDir, "no_backup"), LegacyVoiceMemory.FILE_NAME),
        toggles = toggles,
        journal = journal,
        runtime = runtime,
        action = action,
        clock = clock,
        log = log,
    )
}
