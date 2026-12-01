package dev.nightjar.mast.dal.api.provider

import dev.nightjar.mast.dal.api.model.ModemRunState
import dev.nightjar.mast.dal.api.model.QdbStatus
import dev.nightjar.mast.dal.api.plugin.Plugin
import kotlinx.coroutines.flow.StateFlow
import nightjar.contract.v1.ModemBuildInfo

/**
 * Reads the modem build, run state and decoder data state.
 *
 * @since apiLevel 1
 */
public interface ModemInfoProvider : Plugin {
    /** Reads the modem build. It serves the modem build capability and the decoder match check. */
    public suspend fun buildInfo(): ModemBuildInfo

    /** The run state of the modem. It serves the modem crash detection and the Health screen. */
    public val modemState: StateFlow<ModemRunState>

    /** Reads the state of the modem message database. It serves the decoder data capability. */
    public suspend fun qdbStatus(): QdbStatus
}
