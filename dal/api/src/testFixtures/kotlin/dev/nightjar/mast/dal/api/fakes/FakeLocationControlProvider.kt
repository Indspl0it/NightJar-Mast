package dev.nightjar.mast.dal.api.fakes

import dev.nightjar.mast.dal.api.model.LocationControl
import dev.nightjar.mast.dal.api.model.LocationControlState
import dev.nightjar.mast.dal.api.model.SuplConfig
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.LocationControlProvider
import kotlinx.coroutines.awaitCancellation

/**
 * An in-memory [LocationControlProvider].
 *
 * Every change runs these checks in order. A refused or failed change leaves the state unchanged.
 * 1. The journal transaction is valid ([txnCheck]), else [RefuseReason.NO_TXN].
 * 2. The emergency state is not checked.
 *    Emergency positioning must never change. A restoring change, which sets a control back to
 *    its value in the initial state, is allowed in every emergency state: restoring the original
 *    is never blocked.
 * 3. An injected fault, if any, gives its result. [FakeFault.AppliedButReadBackDiffers] instead
 *    applies the change after the check 4 and returns [ControlResult.Failed] with
 *    [READ_BACK_MISMATCH_TEXT]. For a legacy setting the corrupt read-back value is stored.
 * 4. A legacy setting name is one of the settings in the initial state, else
 *    [RefuseReason.NOT_ALLOW_LISTED].
 *
 * A legacy setting change returns [ControlResult.Done] with the new value read back. The other
 * changes have no read-back value.
 *
 * @param initial The initial state. Its legacy setting names are the settings that the device
 *   profile exposes.
 * @param liveControls The controls that take effect without a restart.
 */
public class FakeLocationControlProvider(
    initial: LocationControlState = LocationControlState(
        supl = SuplConfig(enabled = true, host = null, port = null, mode = SuplConfig.Mode.MS_BASED),
        xtraEnabled = true,
        lppEnabled = true,
        mdtDisabled = false,
    ),
    liveControls: Set<LocationControl> = LocationControl.entries.toSet(),
    override val meta: PluginMeta = fakeMeta("fake_location_control"),
) : LocationControlProvider {
    private val lock = Any()
    private val original: LocationControlState = initial.copy(legacyKnobsHex = initial.legacyKnobsHex.toMap())
    private var current: LocationControlState = original
    private val live: Set<LocationControl> = liveControls.toSet()

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults, keyed by method name. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    /** The journal check. A transaction that fails it is refused with [RefuseReason.NO_TXN]. */
    @Volatile public var txnCheck: (TxnId) -> Boolean = DEFAULT_TXN_CHECK

    /** The current state, without a recorded call. */
    public val currentState: LocationControlState
        get() = synchronized(lock) { current }

    override suspend fun state(): LocationControlState {
        callLog.record("state")
        faults.take("state")?.let { fault ->
            if (fault == FakeFault.Hang) awaitCancellation()
            return LocationControlState(supl = null, xtraEnabled = null, lppEnabled = null, mdtDisabled = null)
        }
        return currentState
    }

    override suspend fun setSupl(config: SuplConfig, txn: TxnId): ControlResult {
        callLog.record("setSupl", config, txn)
        return change("setSupl", txn) { current = current.copy(supl = config) }
    }

    override suspend fun setXtra(enabled: Boolean, txn: TxnId): ControlResult {
        callLog.record("setXtra", enabled, txn)
        return change("setXtra", txn) {
            current = current.copy(xtraEnabled = enabled)
        }
    }

    override suspend fun setLppEnabled(enabled: Boolean, txn: TxnId): ControlResult {
        callLog.record("setLppEnabled", enabled, txn)
        return change("setLppEnabled", txn) {
            current = current.copy(lppEnabled = enabled)
        }
    }

    override suspend fun setMdtDisabled(disabled: Boolean, txn: TxnId): ControlResult {
        callLog.record("setMdtDisabled", disabled, txn)
        return change("setMdtDisabled", txn) {
            current = current.copy(mdtDisabled = disabled)
        }
    }

    override suspend fun setLegacyKnob(knob: String, value: ByteArray, txn: TxnId): ControlResult {
        callLog.record("setLegacyKnob", knob, value, txn)
        val copy = value.copyOf()
        guardChange(txn, txnCheck)?.let { return it }
        val fault = faults.take("setLegacyKnob")
        if (fault != null && fault !is FakeFault.AppliedButReadBackDiffers) return fault.toControlResult()
        return synchronized(lock) {
            if (knob !in current.legacyKnobsHex) {
                ControlResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "the device profile does not expose this setting")
            } else if (fault is FakeFault.AppliedButReadBackDiffers) {
                val stored = fault.readBack ?: copy
                current = current.copy(legacyKnobsHex = current.legacyKnobsHex + (knob to stored.toLowerHex()))
                ControlResult.Failed(READ_BACK_MISMATCH_TEXT)
            } else {
                current = current.copy(legacyKnobsHex = current.legacyKnobsHex + (knob to copy.toLowerHex()))
                ControlResult.Done(readBack = copy.copyOf())
            }
        }
    }

    override fun appliesLive(control: LocationControl): Boolean {
        callLog.record("appliesLive", control)
        return control in live
    }

    private suspend fun change(method: String, txn: TxnId, apply: () -> Unit): ControlResult {
        guardChange(txn, txnCheck)?.let { return it }
        val fault = faults.take(method)
        if (fault != null && fault !is FakeFault.AppliedButReadBackDiffers) return fault.toControlResult()
        synchronized(lock) { apply() }
        return if (fault != null) ControlResult.Failed(READ_BACK_MISMATCH_TEXT) else ControlResult.Done(readBack = null)
    }

    public companion object {
        /** The method names that accept faults. */
        public val METHODS: Set<String> =
            setOf("state", "setSupl", "setXtra", "setLppEnabled", "setMdtDisabled", "setLegacyKnob")
    }
}

/** The bytes as lower-case hexadecimal text, two characters per byte. */
public fun ByteArray.toLowerHex(): String = joinToString(separator = "") { "%02x".format(it.toInt() and 0xFF) }
