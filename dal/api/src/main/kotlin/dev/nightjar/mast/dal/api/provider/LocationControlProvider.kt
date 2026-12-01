package dev.nightjar.mast.dal.api.provider

import dev.nightjar.mast.dal.api.model.LocationControl
import dev.nightjar.mast.dal.api.model.LocationControlState
import dev.nightjar.mast.dal.api.model.SuplConfig
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * Reads and changes the controls for network-assisted positioning.
 *
 * Every change takes a journal transaction and returns a [ControlResult]. A change is skipped while a call is active: the apply path makes one call-state check.
 * Android keeps emergency positioning on its own path. These controls do not change that path.
 *
 * @since apiLevel 1
 */
public interface LocationControlProvider : Plugin {
    /** Reads the state of all positioning controls. It serves the Location screen. */
    public suspend fun state(): LocationControlState

    /** Sets the assisted positioning server configuration. It serves the SUPL control. */
    public suspend fun setSupl(config: SuplConfig, txn: TxnId): ControlResult

    /** Sets the download of satellite orbit data. It serves the XTRA control. */
    public suspend fun setXtra(enabled: Boolean, txn: TxnId): ControlResult

    /** Allows or blocks position requests through the positioning protocol. It serves the LPP gate. */
    public suspend fun setLppEnabled(enabled: Boolean, txn: TxnId): ControlResult

    /** Blocks or allows drive-test reports with location. It serves the drive-test report block. */
    public suspend fun setMdtDisabled(disabled: Boolean, txn: TxnId): ControlResult

    /**
     * Sets one legacy positioning setting from the device profile. It serves the legacy
     * positioning controls.
     *
     * @param knob The setting name from the device profile.
     * @param value The new value.
     */
    public suspend fun setLegacyKnob(knob: String, value: ByteArray, txn: TxnId): ControlResult

    /**
     * True when a change of [control] takes effect without a restart. The value comes from the
     * device profile.
     */
    public fun appliesLive(control: LocationControl): Boolean
}
