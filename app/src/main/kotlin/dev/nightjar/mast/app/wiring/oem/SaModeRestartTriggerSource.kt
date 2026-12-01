package dev.nightjar.mast.app.wiring.oem

import dev.nightjar.mast.oem.oplus.samode.OplusSaModeConfigSource
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds

/**
 * A second pass of every SIM some time after each modem restart, for the OEM 5G mode.
 *
 * The 5G mode does not survive a modem restart: the phone process puts back its user mode, some
 * time after the modem runs again. The bus pass at the restart can come before that, so this
 * source asks for one more pass `reapply_delay_s` (profile data) later. Then the 5G mode
 * action finds the user mode and applies the profile mode again. A phone without 5G mode data, or
 * with a delay of 0, gets no extra pass.
 *
 * @param restarts the modem restart requests of the bus (the bus trigger source).
 */
class SaModeRestartTriggerSource(
    private val restarts: ReconcileTriggerSource,
    private val config: OplusSaModeConfigSource,
) : ReconcileTriggerSource {
    override val name: String = "oem_sa_mode_restart"

    override fun triggers(): Flow<ReconcileTrigger> = flow {
        // The profile is read off the main thread.
        val seconds = withContext(Dispatchers.IO) { config.config()?.reapplyDelaySeconds } ?: 0
        if (seconds <= 0) return@flow
        restarts.triggers()
            .filter { it.cause == TriggerCause.MODEM_RESTART }
            .transform {
                delay(seconds.seconds)
                emit(ReconcileTrigger(TriggerCause.MODEM_RESTART))
            }
            .collect { emit(it) }
    }
}
