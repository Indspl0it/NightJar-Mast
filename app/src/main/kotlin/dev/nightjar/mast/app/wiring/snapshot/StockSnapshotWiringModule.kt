package dev.nightjar.mast.app.wiring.snapshot

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.dal.api.provider.SimProvider
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadDevice
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadInventorySource
import dev.nightjar.mast.enforcement.actions.radio_kill_switch.AirplaneModePort
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.AgpsSettingPort
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.snapshot.FrameworkStockSource
import dev.nightjar.mast.enforcement.snapshot.RootBinderStockSource
import dev.nightjar.mast.enforcement.snapshot.SimSerialSource
import dev.nightjar.mast.enforcement.snapshot.SnapshotScope
import dev.nightjar.mast.enforcement.snapshot.StockCaptureGate
import dev.nightjar.mast.enforcement.snapshot.StockItem
import dev.nightjar.mast.enforcement.snapshot.StockPriorRecorder
import dev.nightjar.mast.enforcement.snapshot.StockSnapshotCoordinator
import dev.nightjar.mast.enforcement.snapshot.StockSnapshotPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The app wiring of the stock snapshot.
 *
 * - [BridgeStockSnapshotPort] is both the port of the coordinator and the recorder of priors, over
 *   the bridge commands.
 * - [StockSnapshotCoordinator] is also the capture gate of the root helper: a change starts the
 *   snapshot of its scope and runs at once, without waiting for it. The sources of the app items are contributed with `@IntoSet`, so a
 *   feature adds its own and no shared list changes.
 * - A start task runs [StockSnapshotTrigger] for the life of the process.
 */
@Module
@InstallIn(SingletonComponent::class)
object StockSnapshotWiringModule {
    /** The name of the app-start task in logs. */
    const val TASK_NAME: String = "stock_snapshot"

    @Provides
    @Singleton
    fun bridgeStockSnapshotPort(commands: Provider<BridgeCommands>): BridgeStockSnapshotPort =
        BridgeStockSnapshotPort({ commands.get() }, System::currentTimeMillis)

    @Provides
    fun stockSnapshotPort(port: BridgeStockSnapshotPort): StockSnapshotPort = port

    @Provides
    fun stockPriorRecorder(port: BridgeStockSnapshotPort): StockPriorRecorder = port

    @Provides
    @Singleton
    fun simSerialSource(
        sims: Provider<SimProvider>,
        @ApplicationContext context: Context,
        invoker: Provider<RootBinderInvoker>,
    ): SimSerialSource = RootBinderSimSerialSource(
        invoker = invoker,
        fallback = SubscriptionSimSerialSource(
            serials = SubscriptionSimSerialSource.androidReader(context),
            present = { sims.get().slots.value.filter { it.present }.map { it.slot.index } },
            io = Dispatchers.IO,
        ),
    )

    // The sources are taken as a Provider: a source reads through the root helper invoker, and the
    // invoker takes the capture gate, which is this coordinator.
    @Provides
    @Singleton
    fun stockSnapshotCoordinator(
        port: StockSnapshotPort,
        sources: Provider<Set<@JvmSuppressWildcards FrameworkStockSource>>,
        serials: SimSerialSource,
        log: AndroidEnforcementLog,
        @AppStartScope scope: CoroutineScope,
    ): StockSnapshotCoordinator = StockSnapshotCoordinator(port, { sources.get() }, serials, log, scope)

    @Provides
    fun stockCaptureGate(coordinator: StockSnapshotCoordinator): StockCaptureGate = coordinator

    @Provides
    @IntoSet
    fun rootBinderStockSource(invoker: Provider<RootBinderInvoker>): FrameworkStockSource =
        object : FrameworkStockSource {
            private val source by lazy { RootBinderStockSource(invoker.get()) }

            override suspend fun read(scope: SnapshotScope, slot: Int, only: Set<String>?): List<StockItem> =
                source.read(scope, slot, only)
        }

    @Provides
    @IntoSet
    fun airplaneStockSource(airplane: AirplaneModePort): FrameworkStockSource = AirplaneStockSource(airplane)

    /** The uploader packages, upload settings and the A-GPS setting of the matched device profile. */
    @Provides
    @IntoSet
    fun profileStockSource(
        inventory: LogUploadInventorySource,
        device: LogUploadDevice,
        agps: AgpsSettingPort,
    ): FrameworkStockSource = ProfileStockSource(inventory, device, agps)

    /**
     * A failed root helper start waits for an event: each resume event (app in the foreground,
     * phone unlocked) lets the next call try once. No timer.
     */
    @Provides
    @IntoSet
    fun rootHelperStartEventTask(
        invoker: Provider<RootBinderInvoker>,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "root_helper_start_event"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            scope.launch {
                var seen = resume.generation.value
                while (true) {
                    resume.awaitAfter(seen)
                    seen = resume.generation.value
                    invoker.get().startPossible()
                }
            }
        }
    }

    @Provides
    @IntoSet
    fun stockSnapshotTask(
        client: Provider<BridgeClient>,
        sims: Provider<SimProvider>,
        coordinator: Provider<StockSnapshotCoordinator>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = TASK_NAME
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            // Built inside the scope, off the main thread, so the first build of the bridge client
            // and the SIM provider cannot touch the disk on the main thread.
            scope.launch {
                StockSnapshotTrigger(client.get().health, sims.get().slots, coordinator.get()).run()
            }
        }
    }
}
