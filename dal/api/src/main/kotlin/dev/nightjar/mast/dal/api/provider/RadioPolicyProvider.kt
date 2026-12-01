package dev.nightjar.mast.dal.api.provider

import dev.nightjar.mast.dal.api.model.BandPreference
import dev.nightjar.mast.dal.api.model.NetTypeReason
import dev.nightjar.mast.dal.api.model.NetTypeSet
import dev.nightjar.mast.dal.api.model.RadioPowerState
import dev.nightjar.mast.dal.api.model.TransparencyState
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import nightjar.contract.v1.CellKey
import kotlin.time.Duration

/**
 * Reads and changes the network policy of the radio.
 *
 * Every change takes a journal transaction and returns a [ControlResult]. A change is skipped while a call is active: the apply path makes one call-state check.
 *
 * @since apiLevel 1
 */
public interface RadioPolicyProvider : Plugin {
    /** Reads the allowed network types of [sim]. It serves the network type controls. */
    public suspend fun allowedNetTypes(sim: SimSlot): NetTypeSet

    /**
     * Sets the allowed network types of [sim] for one [reason] layer. It serves the 2G block, the
     * 3G block and the allowed network types control.
     */
    public suspend fun setAllowedNetTypes(
        sim: SimSlot,
        netTypes: NetTypeSet,
        reason: NetTypeReason,
        txn: TxnId,
    ): ControlResult

    /**
     * Reads whether the radio allows a connection without encryption. Null means that the backend
     * cannot tell. It serves the encryption requirement control.
     */
    public suspend fun nullCipherAllowed(): Boolean?

    /** Allows or blocks a connection without encryption. It serves the encryption requirement. */
    public suspend fun setNullCipherAllowed(allowed: Boolean, txn: TxnId): ControlResult

    /** Reads the state of the network transparency notifications. */
    public suspend fun transparency(): TransparencyState

    /**
     * Sets the network transparency notifications. It serves the transparency control: reports of
     * identifier requests and of connections without protection.
     */
    public suspend fun setTransparency(
        identifierDisclosure: Boolean,
        securityAlgorithms: Boolean,
        txn: TxnId,
    ): ControlResult

    /** Reads whether 5G standalone registration is on for [sim]. Null means that the backend cannot tell. */
    public suspend fun n1Mode(sim: SimSlot): Boolean?

    /** Sets 5G standalone registration for [sim]. It serves the 5G standalone control. */
    public suspend fun setN1Mode(sim: SimSlot, enabled: Boolean, txn: TxnId): ControlResult

    /** Reads the band preference of [sim]. */
    public suspend fun bandPreference(sim: SimSlot): BandPreference

    /** Sets the band preference of [sim]. It serves the band preference control. */
    public suspend fun setBandPreference(sim: SimSlot, pref: BandPreference, txn: TxnId): ControlResult

    /** Reads the power state of the radio. It serves the radio power capability. */
    public suspend fun radioPower(): RadioPowerState

    /** Sets airplane mode. It serves the radio power control and the airplane mode action. */
    public suspend fun setAirplaneMode(on: Boolean, txn: TxnId): ControlResult

    /**
     * Asks the modem to select a cell again on [sim]. It serves the reselection action. The call
     * causes signalling, so the signalling rate limit applies.
     */
    public suspend fun requestReselection(sim: SimSlot, txn: TxnId): ControlResult

    /**
     * Tells the modem to not use [cell] on [sim] for [duration]. It serves the cell avoid action.
     * The call causes signalling, so the signalling rate limit applies.
     */
    public suspend fun avoidCell(sim: SimSlot, cell: CellKey, duration: Duration, txn: TxnId): ControlResult

    /** Removes the avoid rule for [cell] on [sim]. It serves the revert of the cell avoid action. */
    public suspend fun clearAvoidCell(sim: SimSlot, cell: CellKey, txn: TxnId): ControlResult

    /**
     * Restarts the modem so that a modem setting change takes effect now. It serves the modem
     * restart control. It never uses a crash or debug path.
     */
    public suspend fun restartModem(txn: TxnId): ControlResult
}
