package dev.nightjar.mast.app.wiring.rootbinder

import android.app.Application
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.capabilities.ControlMechanism
import dev.nightjar.mast.app.wiring.capabilities.PortControls
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRevertRecorder
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootHelperLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.JournalMirror
import okio.ByteString.Companion.toByteString
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The app wiring of the root binder invoker and the network-type controller.
 *
 * - [RootHelperLauncher] runs the helper through the root shell of the bridge launcher, the only
 *   class that may start a process. The enforcement module binds the mask port of the
 *   network-type controller to the invoker, and its state store to a file, so this binding
 *   completes the ports of the controller.
 * - [RootBinderRevertRecorder] sends the revert request of each framework setting that the root
 *   binder changes to the bridge (`KIND_JOURNAL_SYNC`). After the app is uninstalled, the bridge
 *   puts those settings back with them.
 * - At app start, a task copies the binder methods that do not work into the capability registry
 *   ([RootBinderCapabilityOverrides]). The registry itself does not change.
 */
@Module
@InstallIn(SingletonComponent::class)
object RootBinderWiringModule {
    @Provides
    @Singleton
    fun rootHelperLauncher(application: Application): RootHelperLauncher =
        ShellRootHelperLauncher(BridgeLauncher.SuShell()) { application.applicationInfo?.sourceDir }

    @Provides
    @Singleton
    fun rootBinderRevertRecorder(commands: Provider<BridgeCommands>): RootBinderRevertRecorder =
        RootBinderRevertRecorder { setting, revert, applied ->
            // The SIM key stays empty: the app cannot make it. The bridge ties a setting that ends
            // in a SIM slot to the key of the SIM in that slot (set by the snapshot of the SIM).
            val entry = JournalMirror.Entry(
                action_id = REVERT_ACTION_ID,
                target = setting,
                prev_bytes = revert.toByteString(),
                prev_absent = false,
                state = EnforcementEvent.Phase.PHASE_APPLIED,
                new_bytes = applied.toByteString(),
            )
            val outcome = commands.get().journalSync(JournalMirror(entries = listOf(entry)))
            check(outcome is CommandOutcome.Success) { "the bridge did not keep the revert: $outcome" }
        }

    @Provides
    @Singleton
    fun rootBinderCapabilityOverrides(registry: CapabilityRegistry): RootBinderCapabilityOverrides =
        RootBinderCapabilityOverrides(registry)

    @Provides
    @IntoSet
    fun rootBinderCapabilityTask(
        invoker: Provider<RootBinderInvoker>,
        overrides: Provider<RootBinderCapabilityOverrides>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = TASK_NAME
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val unavailable = invoker.get().unavailable
            val target = overrides.get()
            scope.launch { unavailable.collect { target.apply(it) } }
        }
    }

    /**
     * The carrier privilege list: the root helper asks the phone service, for each installed
     * package, whether the SIM or the carrier configuration gives it carrier privileges. It needs
     * root, like the helper itself. When the binder method throws or is missing on this phone, the
     * app-start task above turns the capability into a failed probe, so the claim stays honest.
     */
    @Provides
    @IntoSet
    fun carrierPrivilegeControls(): ControlMechanism = PortControls(
        id = CARRIER_PRIVILEGE_CONTROLS,
        capabilities = setOf(RootBinderCapabilityOverrides.CARRIER_PRIVILEGES),
        bound = true,
        needs = PortControls.Needs.ROOT,
    )

    /** The ID of the carrier privilege control claim. */
    const val CARRIER_PRIVILEGE_CONTROLS: String = "control_carrier_privileges"

    /** The action name of the revert records in the bridge journal mirror. */
    const val REVERT_ACTION_ID: String = "root_binder_setting"

    /** The name of the app-start task in logs. */
    const val TASK_NAME: String = "root_binder_capabilities"
}
