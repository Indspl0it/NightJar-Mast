package dev.nightjar.mast.app.wiring.radioactions

import android.content.Context
import android.provider.Settings
import dagger.Module
import dagger.Provides
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.IntoSet
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.oem.OplusCellBarPort
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.app.wiring.policy3.standingValue
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.ipc.ModemRestartLedger
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellAvoidAction
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellAvoidFeatures
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellBarPort
import dev.nightjar.mast.enforcement.actions.cell_avoid.ModemRestartCount
import dev.nightjar.mast.policy.reconcile.schedule.BusTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.enforcement.actions.support.ActionFiles
import dev.nightjar.mast.enforcement.actions.support.JsonActionMemoryStore
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderSelectionChannelsPort
import dev.nightjar.mast.enforcement.mechanisms.selection.CellHistory
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionCellBarPort
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionChannelsPort
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionMemory
import dev.nightjar.mast.oem.oplus.ril.OplusRilPrimitives
import dev.nightjar.mast.store.api.CellDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the cell bar of the cell avoidance actions (the OEM bar where the phone has it, else the
 * band selection of the framework, over the root helper), and adds the mechanism encodings of the
 * avoid suspect cell action.
 */
@Module
@InstallIn(SingletonComponent::class)
object CellAvoidWiringModule {
    @Provides
    @Singleton
    fun selectionChannelsPort(invoker: RootBinderInvoker): SelectionChannelsPort =
        RootBinderSelectionChannelsPort(invoker)

    @Provides
    @Singleton
    fun selectionCellBarPort(
        @ApplicationContext context: Context,
        channels: SelectionChannelsPort,
        cells: CellDao,
    ): SelectionCellBarPort = SelectionCellBarPort(
        port = channels,
        memory = JsonActionMemoryStore(
            file = ActionFiles.file(context, "band-selection.json"),
            serializer = SelectionMemory.serializer(),
            empty = SelectionMemory(),
            io = Dispatchers.IO,
            tag = "NjBandSelection",
        ),
        history = CellHistory { netType, sinceMs ->
            cells.cellsSeenSince(sinceMs).filter { it.netType == netType }.mapNotNull { it.arfcn }
        },
        locator = { CellBarLocator.locate(cells, it) },
    )

    @Provides
    @Singleton
    fun cellBarPort(
        primitives: OplusRilPrimitives,
        cells: CellDao,
        selection: SelectionCellBarPort,
    ): CellBarPort = FallbackCellBarPort(OplusCellBarPort(primitives, cells), selection)

    /** Puts the stored band holds in force again after an app or phone restart. */
    @Provides
    @IntoSet
    fun bandSelectionRestoreTask(
        selection: Provider<SelectionCellBarPort>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "band_selection_restore"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val port = selection.get()
            scope.launch { port.restoreAll() }
        }
    }

    @Provides
    @Singleton
    fun modemRestartCounter(
        @ApplicationContext context: Context,
        bus: EventBus,
        ledger: ModemRestartLedger,
    ): ModemRestartCounter =
        ModemRestartCounter(BusTriggerSource(bus), restartTotal = ledger::total) {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0).toLong()
        }

    @Provides
    fun modemRestartCount(counter: ModemRestartCounter): ModemRestartCount = counter

    /** A pass after the counter rose at each modem restart, so a lost cell bar is applied again. */
    @Provides
    @IntoSet
    fun modemRestartCountTrigger(counter: ModemRestartCounter): ReconcileTriggerSource = counter

    @Provides
    @IntoMap
    @StringKey(CellAvoidFeatures.AVOID_SUSPECT_CELL_ID)
    fun avoidSuspectCellEncoding(): MechanismEncoding = MechanismEncoding { CellAvoidAction.encode(standingValue(it)) }
}
