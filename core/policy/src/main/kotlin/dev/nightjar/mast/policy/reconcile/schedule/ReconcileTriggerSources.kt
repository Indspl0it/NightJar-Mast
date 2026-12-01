package dev.nightjar.mast.policy.reconcile.schedule

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NormalizedEvent

/**
 * One source of reconcile requests, for example the boot signal or a bus event. No source runs on a timer. A module
 * contributes a source through a Hilt `@IntoSet` binding; [ReconcileTriggerHub] collects them all.
 */
interface ReconcileTriggerSource {
    /** A short stable name for logs. */
    val name: String

    /** The requests of this source. The flow may run for the life of the app. */
    fun triggers(): Flow<ReconcileTrigger>
}

/** Asks for one pass of every SIM when it is collected, that is when the app or the bridge starts. */
class BootTriggerSource : ReconcileTriggerSource {
    override val name: String = "boot"

    override fun triggers(): Flow<ReconcileTrigger> = flowOf(ReconcileTrigger(TriggerCause.BOOT))
}

/**
 * Turns bus events into requests:
 * - a SIM change asks for a pass of that SIM, or of every SIM when the event is device-wide;
 * - a modem that is running again after a crash or an offline state asks for a pass of every SIM;
 * - a radio that comes on again (radio on, airplane mode off) asks for a pass of every SIM, because
 *   some OEM services send their own modem settings again at each radio power-on;
 * - a desired-state change of the policy asks for a pass of that SIM.
 *
 * A SIM change of an unknown kind still asks for a pass: an unknown change never counts as no
 * change.
 */
class BusTriggerSource(private val bus: EventBus) : ReconcileTriggerSource {
    override val name: String = "bus"

    override fun triggers(): Flow<ReconcileTrigger> =
        bus.events(FILTER).mapNotNull { triggerOf(it) }

    companion object {
        private val FILTER = EventFilter(
            types = setOf(EventType.SIM_CHANGED, EventType.MODEM_CRASH, EventType.RADIO_POWER_CHANGED, EventType.GENERIC),
        )

        /** The request for [event], or null when the event does not need a pass. */
        fun triggerOf(event: NormalizedEvent): ReconcileTrigger? {
            if (event.sim_changed != null) return ReconcileTrigger(TriggerCause.SIM_CHANGED, slotOrAll(event.sim))
            val crash = event.modem_crash
            if (crash != null) {
                val running = ModemCrash.ModemState.MODEM_STATE_RUNNING
                return if (crash.to_state == running && crash.from_state != running) {
                    ReconcileTrigger(TriggerCause.MODEM_RESTART)
                } else {
                    null
                }
            }
            val power = event.radio_power_changed
            if (power != null) {
                return if (power.radio_on && !power.airplane_mode) ReconcileTrigger(TriggerCause.RADIO_ON) else null
            }
            val generic = event.generic_event ?: return null
            if (generic.type != PolicyStateRepository.EVENT_TYPE) return null
            // A desired-state change of the device-wide policy checks the device-wide lane.
            return ReconcileTrigger(TriggerCause.DESIRED_STATE_CHANGED, slotOrAll(event.sim, deviceIsAll = false))
        }

        /**
         * The SIM of an event sim index: one slot, or null (every SIM) for an index that is not a slot.
         * With [deviceIsAll], the device-wide index also means every SIM.
         */
        private fun slotOrAll(index: Int, deviceIsAll: Boolean = true): SimSlot? = when {
            index < SimSlot.DEVICE.index -> null
            index == SimSlot.DEVICE.index -> if (deviceIsAll) null else SimSlot.DEVICE
            else -> SimSlot(index)
        }
    }
}
