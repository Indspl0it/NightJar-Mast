package dev.nightjar.mast.app.wiring.enforcement

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.IntoSet
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.capabilities.ControlMechanism
import dev.nightjar.mast.app.wiring.capabilities.ModemConfigControls
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.command.BridgeModemConfigProvider
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigProvider
import dev.nightjar.mast.enforcement.actions.pdc_mcfg_selection.PdcMcfgSelectionAction
import javax.inject.Singleton

/**
 * Binds the modem configuration selection:
 * - [ModemConfigProvider]: the bridge client over the modem configuration service. Changes go only
 *   through the bridge guarded writer, which accepts them only while research mode is on.
 * - The capability claim of the selection ([ModemConfigControls]).
 * - The mechanism encoding of the action: `off` is the stock configuration, `mode:cfg_<hex>` names
 *   one configuration.
 */
@Module
@InstallIn(SingletonComponent::class)
object ModemConfigWiringModule {
    @Provides
    @Singleton
    fun modemConfigs(commands: BridgeCommands): ModemConfigProvider = BridgeModemConfigProvider(commands)

    @Provides
    @IntoSet
    fun modemConfigControls(): ControlMechanism = ModemConfigControls

    @Provides
    @IntoMap
    @StringKey(PdcMcfgSelectionAction.ID)
    fun pdcMcfgSelectionEncoding(): MechanismEncoding = MechanismEncoding { PdcMcfgSelectionAction.encode(it) }
}
