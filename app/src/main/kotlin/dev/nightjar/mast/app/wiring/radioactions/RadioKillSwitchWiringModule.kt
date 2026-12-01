package dev.nightjar.mast.app.wiring.radioactions

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.app.wiring.policy3.standingValue
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.enforcement.actions.radio_kill_switch.AirplaneModePort
import dev.nightjar.mast.enforcement.actions.radio_kill_switch.PriorRecordingAirplaneModePort
import dev.nightjar.mast.enforcement.actions.radio_kill_switch.RadioKillSwitchAction
import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.snapshot.StockCaptureGate
import dev.nightjar.mast.enforcement.snapshot.StockPriorRecorder
import kotlinx.coroutines.Dispatchers
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the airplane mode of the radio kill switch to the bridge system command (with the root
 * shell as the fallback), and adds the mechanism encoding of the switch.
 */
@Module
@InstallIn(SingletonComponent::class)
object RadioKillSwitchWiringModule {
    @Provides
    @Singleton
    fun airplaneModePort(
        @ApplicationContext context: Context,
        requests: Provider<BridgeRequests>,
        priors: StockPriorRecorder,
        gate: StockCaptureGate,
        log: AndroidEnforcementLog,
    ): AirplaneModePort = PriorRecordingAirplaneModePort(
        BridgeAirplaneModePort({ requests.get() }, BridgeLauncher.SuShell(), context.contentResolver, Dispatchers.IO),
        priors,
        gate,
        log,
    )

    @Provides
    @IntoMap
    @StringKey(RadioKillSwitchAction.ID)
    fun radioKillSwitchEncoding(): MechanismEncoding = MechanismEncoding { RadioKillSwitchAction.encode(standingValue(it)) }
}
