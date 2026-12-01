package dev.nightjar.mast.enforcement.actions.radio_kill_switch

import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.snapshot.PutBack
import dev.nightjar.mast.enforcement.snapshot.StockCaptureGate
import dev.nightjar.mast.enforcement.snapshot.StockItem
import dev.nightjar.mast.enforcement.snapshot.StockKeys
import dev.nightjar.mast.enforcement.snapshot.StockPriorRecorder
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * An [AirplaneModePort] that keeps the airplane mode outside the app before NightJar first changes
 * it, so that the bridge can put it back after an uninstall. The kill switch memory lives in app
 * data, which an uninstall removes.
 *
 * - A change that really changes the mode starts the snapshot of the global scope without waiting,
 *   then records the mode as it is now. The change always runs at once. When the bridge does not
 *   keep the value, or the snapshot is not finished, the log says that the old value was not saved.
 * - The record is made once per process. The bridge keeps the first value, which is the stock one,
 *   so a later change (the turn-off at the end of a power cycle) needs no new record.
 * - A put-back (the caller runs with [PutBack]) and a change to the mode that is already set pass
 *   at once.
 * - A mode that cannot be read is changed without a record: nothing is known to keep.
 * - The next change records again. The user notice comes from the enforcement runtime.
 */
class PriorRecordingAirplaneModePort(
    private val delegate: AirplaneModePort,
    private val priors: StockPriorRecorder,
    private val gate: StockCaptureGate,
    private val log: EnforcementLog,
) : AirplaneModePort {
    private val kept = AtomicBoolean(false)

    override suspend fun isOn(): Boolean? = delegate.isOn()

    override suspend fun set(on: Boolean): ControlResult {
        if (currentCoroutineContext()[PutBack] != null || kept.get()) return delegate.set(on)
        val snapshotReady = gate.beforeChange(null)
        val now = delegate.isOn()
        if (now == null || now == on) return delegate.set(on)
        val item = StockItem.value(StockKeys.AIRPLANE, if (now) ON else OFF)
        if (priors.record(item, NOT_TIED_TO_A_SIM)) {
            kept.set(true)
            if (!snapshotReady) log.warn("Airplane mode changed before the stock snapshot finished. The old value may not be saved.")
        } else {
            log.warn("The airplane mode was not kept outside the app. The change was made, and the old value was not saved.")
        }
        return delegate.set(on)
    }

    private companion object {
        const val ON = "1"
        const val OFF = "0"
        const val NOT_TIED_TO_A_SIM = -1
    }
}
