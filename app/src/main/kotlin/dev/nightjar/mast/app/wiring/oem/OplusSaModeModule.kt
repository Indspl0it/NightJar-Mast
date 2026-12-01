package dev.nightjar.mast.app.wiring.oem

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.IntoSet
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.backend.iradio3.policy.Hal3RadioPolicy
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.enforcement.actions.sa_n1_mode.HalN1ModeAction
import dev.nightjar.mast.enforcement.actions.sa_n1_mode.N1ModeMemory
import dev.nightjar.mast.enforcement.actions.sa_n1_mode.N1ModePort
import dev.nightjar.mast.enforcement.actions.support.ActionFiles
import dev.nightjar.mast.enforcement.actions.support.JsonActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.PreferredAction
import dev.nightjar.mast.enforcement.snapshot.FrameworkStockSource
import dev.nightjar.mast.enforcement.snapshot.StockItem
import dev.nightjar.mast.enforcement.snapshot.StockPriorRecorder
import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.oem.oplus.samode.FileSaModeMemoryStore
import dev.nightjar.mast.oem.oplus.samode.OplusPriorRecorder
import dev.nightjar.mast.oem.oplus.samode.OplusRootShell
import dev.nightjar.mast.oem.oplus.samode.OplusSaModeAction
import dev.nightjar.mast.oem.oplus.samode.OplusSaModeConfig
import dev.nightjar.mast.oem.oplus.samode.OplusSaModeConfigSource
import dev.nightjar.mast.oem.oplus.samode.OplusSaModePort
import dev.nightjar.mast.oem.oplus.samode.ShellOplusSaModePort
import dev.nightjar.mast.policy.reconcile.schedule.BusTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Singleton

/**
 * The 5G mode feature: on OPLUS phones the OEM 5G mode service ([OplusSaModeAction]), on other
 * phones N1 mode of the radio HAL ([HalN1ModeAction]). On OPLUS phones the service name, the transaction
 * codes and the modes come from the matched device profile (`oem.oplus.sa_mode` and
 * `oem.oplus.sa_mode_service`). A phone without them has no configuration: the action then
 * refuses each change and the control capability is not offered.
 */
@Module
@InstallIn(SingletonComponent::class)
object OplusSaModeModule {
    /** The time limit of one `service call`. The getter waits for the modem. */
    private const val TIMEOUT_MS: Long = 15_000L

    @Provides
    @Singleton
    fun saModeConfig(matched: MatchedDeviceProfile): OplusSaModeConfigSource {
        val config by lazy { configOf(matched.profile) }
        return OplusSaModeConfigSource { config }
    }

    @Provides
    @Singleton
    fun saModePort(source: OplusSaModeConfigSource): OplusSaModePort =
        ShellOplusSaModePort(rootShell(BridgeLauncher.SuShell()), source)

    @Provides
    @IntoSet
    @Singleton
    fun saModeAction(
        @ApplicationContext context: Context,
        port: OplusSaModePort,
        source: OplusSaModeConfigSource,
        hal: Hal3RadioPolicy,
        priors: StockPriorRecorder,
    ): ActionPlugin = PreferredAction(
        preferred = OplusSaModeAction(
            port = port,
            source = source,
            // Only the path is built here; the store creates the folder at its first write.
            memory = FileSaModeMemoryStore(
                File(File(context.dataDir, "no_backup"), "oplus-sa-mode.txt"),
                Dispatchers.IO,
            ),
            // The stock mode goes to the stock snapshot of the bridge before the first change.
            priors = OplusPriorRecorder { slot, mode ->
                priors.record(StockItem.value(OplusSaModeAction.STOCK_KEY, mode.toString()), slot)
            },
        ),
        preferredMechanism = OplusSaModeAction.MECHANISM,
        // The OEM 5G mode service wins on a phone whose profile describes it.
        preferredWorks = { source.config() != null },
        // Other phones use N1 mode of the radio HAL.
        fallback = HalN1ModeAction(
            port = halN1Port(hal),
            memory = JsonActionMemoryStore(
                file = ActionFiles.file(context, "hal-n1-mode.json"),
                serializer = N1ModeMemory.serializer(),
                empty = N1ModeMemory(),
                io = Dispatchers.IO,
                tag = "NjHalN1Memory",
            ),
        ),
    )

    /** N1 mode through the radio HAL policy of the phone service. */
    fun halN1Port(hal: Hal3RadioPolicy): N1ModePort = object : N1ModePort {
        override suspend fun read(sim: SimSlot): Boolean? = hal.n1Mode(sim)

        override suspend fun set(sim: SimSlot, enabled: Boolean, txn: TxnId): ControlResult =
            hal.setN1Mode(sim, enabled, txn)
    }

    /** The stock 5G mode of each SIM goes to the stock snapshot from here, so the snapshot names no OEM. */
    @Provides
    @IntoSet
    fun saModeStockSource(config: OplusSaModeConfigSource, port: OplusSaModePort): FrameworkStockSource =
        OplusSaModeStockSource(config, port)

    @Provides
    @IntoSet
    fun saModeRestartTrigger(bus: EventBus, source: OplusSaModeConfigSource): ReconcileTriggerSource =
        SaModeRestartTriggerSource(BusTriggerSource(bus), source)

    @Provides
    @IntoMap
    @StringKey(OplusSaModeAction.FEATURE_ID)
    fun saModeEncoding(): MechanismEncoding = MechanismEncoding { OplusSaModeAction.encode(it) }

    /** The 5G mode configuration of [profile], or null when it is not an OPLUS profile with the data. */
    fun configOf(profile: DeviceProfile?): OplusSaModeConfig? {
        if (profile?.oemExtension != OplusExtension.VENDOR) return null
        return OplusSaModeConfig.from(oplusItemsOf(profile.oem))
    }

    /**
     * True when the 5G mode service answers a read on any slot. The capability claim uses it. No
     * configuration, no root or no answer gives false.
     */
    suspend fun serviceAnswers(source: OplusSaModeConfigSource, port: OplusSaModePort): Boolean {
        if (source.config() == null) return false
        return (0..1).any { slot -> port.read(slot) != null }
    }

    /** True when the radio HAL answers a read of N1 mode on any slot. The capability claim uses it. */
    suspend fun halAnswers(hal: Hal3RadioPolicy): Boolean = (0..1).any { slot -> hal.n1Mode(SimSlot(slot)) != null }

    private fun rootShell(shell: BridgeLauncher.RootShell): OplusRootShell = OplusRootShell { script, asUid ->
        withContext(Dispatchers.IO) {
            try {
                // The bridge launcher builds the uid switch; it refuses a command it cannot quote.
                val text = if (asUid == null) script else BridgeLauncher.scriptAsUid(asUid, script)
                // A shell that did not start ends with -1, which is not 0 either.
                shell.run(text, TIMEOUT_MS).takeIf { it.exitCode == 0 }?.stdout
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                null
            }
        }
    }
}
