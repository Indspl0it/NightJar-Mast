package dev.nightjar.mast.app.wiring.enforcement

import android.content.Context
import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.health.DiagProbe
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigProvider
import dev.nightjar.mast.enforcement.actions.nv_knob_explorer.CarrierDefaults
import dev.nightjar.mast.enforcement.actions.nv_knob_explorer.AssetKnobCatalogSource
import dev.nightjar.mast.enforcement.actions.nv_knob_explorer.KnobCatalogSource
import dev.nightjar.mast.enforcement.backup.ModemBuildSource
import javax.inject.Singleton

/**
 * Binds the inputs of the modem setting explorer that have a real source in the app:
 * - [KnobCatalogSource]: the bundled catalogue asset, through [AssetKnobCatalogSource].
 * - [ModemBuildSource]: the modem build from the bridge probe report, through
 *   [ProbeModemBuildSource]. Other users of the optional build source get it too.
 * - [CarrierDefaults]: the value that the operator configuration sets, read by the bridge from the
 *   carrier configuration image of the active modem configuration ([BridgeCarrierDefaults]). A
 *   phone whose device profile has no image folder shows no carrier default, with the reason.
 *
 * The modem file store and the device profile come from [NvWriteWiringModule]. The explorer sees
 * only the read operations of the store.
 */
@Module
@InstallIn(SingletonComponent::class)
object NvExplorerWiringModule {

    @Provides
    @Singleton
    fun knobCatalogSource(@ApplicationContext context: Context): KnobCatalogSource =
        AssetKnobCatalogSource(context.assets)

    @Provides
    @Singleton
    fun carrierDefaults(configs: ModemConfigProvider, commands: BridgeCommands): CarrierDefaults =
        BridgeCarrierDefaults(
            configs = configs,
            lookup = { id, alts, path -> commands.mcfgDefaults(id, listOf(path), alts) },
            nowMs = SystemClock::elapsedRealtime,
        )

    @Provides
    @Singleton
    fun modemBuildSource(probe: DiagProbe): ModemBuildSource = ProbeModemBuildSource(probe)
}
