package dev.nightjar.mast.app.wiring.radioactions

import dev.nightjar.mast.enforcement.actions.cell_avoid.ModemRestartCount
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import java.util.concurrent.atomic.AtomicLong

/**
 * Counts the modem restarts, so that a modem setting that the modem forgets at a restart (the
 * cell bar) shows as lost. It is also a reconcile trigger source: it raises the number first and
 * then asks for a pass, so the pass reads the new number. No timer.
 *
 * The number holds the boot count of the phone in its upper part, so a phone reboot also counts
 * as a restart, also when the app was not running.
 *
 * The lower part is the persistent restart total of the bridge client ([restartTotal]). The
 * client raises it once for each restart before the restart reaches the bus: for a live restart,
 * for a restart that came in the replay of the event ring, and for a restart that came while the
 * app was not running and that the client read from the restart record of the bridge. So the
 * number survives the death of the app and a restart is never counted twice. Without
 * [restartTotal] the counter counts the restart requests that it sees, in memory only.
 *
 * @param restarts the modem restart requests of the bus (the bus trigger source).
 * @param restartTotal the persistent restart total, or null to count in memory.
 * @param bootCount the boot count of the phone.
 */
class ModemRestartCounter(
    private val restarts: ReconcileTriggerSource,
    private val restartTotal: (() -> Long)? = null,
    private val bootCount: () -> Long,
) : ModemRestartCount, ReconcileTriggerSource {
    private val sinceBoot = AtomicLong(0L)

    override val name: String = "modem_restart_count"

    override fun count(): Long = bootCount() * BOOT_STEP + (restartTotal?.invoke() ?: sinceBoot.get())

    override fun triggers(): Flow<ReconcileTrigger> = restarts.triggers()
        .filter { it.cause == TriggerCause.MODEM_RESTART }
        .map {
            // With the persistent total the client raised the number before the event came here.
            if (restartTotal == null) sinceBoot.incrementAndGet()
            ReconcileTrigger(TriggerCause.MODEM_RESTART)
        }

    private companion object {
        const val BOOT_STEP: Long = 1_000_000L
    }
}
