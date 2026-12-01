package dev.nightjar.mast.enforcement.actions.radio_kill_switch

import dev.nightjar.mast.dal.api.plugin.ControlResult

/**
 * Airplane mode of the phone. The app binds it: the state from the global settings, the change
 * through a fixed root command of the connectivity service, which also sends the system broadcast
 * of the change. No caller text reaches the command.
 */
interface AirplaneModePort {
    /** True when airplane mode is on, false when it is off, null when it cannot be read. */
    suspend fun isOn(): Boolean?

    /**
     * Sets airplane mode to [on]. [ControlResult.Done] means the command ran; the caller reads the
     * state back. [ControlResult.Refused] or [ControlResult.Failed] means nothing changed.
     */
    suspend fun set(on: Boolean): ControlResult
}
