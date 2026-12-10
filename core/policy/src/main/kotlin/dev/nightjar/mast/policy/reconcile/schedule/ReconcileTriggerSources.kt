package dev.nightjar.mast.policy.reconcile.schedule

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState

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
 *
 * It also asks for a [TriggerCause.PHONE_READY] pass of a SIM when the SIM is registered on a
 * network again after a modem restart, a SIM change or a time without service (see
 * [PhoneReadyTracker]). Each collection keeps its own tracker.
 */
class BusTriggerSource(private val bus: EventBus) : ReconcileTriggerSource {
    override val name: String = "bus"

    override fun triggers(): Flow<ReconcileTrigger> = flow {
        val ready = PhoneReadyTracker()
        bus.events(FILTER).collect { event ->
            triggerOf(event)?.let { emit(it) }
            ready.onEvent(event)?.let { emit(it) }
        }
    }

    companion object {
        private val FILTER = EventFilter(
            types = setOf(
                EventType.SIM_CHANGED,
                EventType.MODEM_CRASH,
                EventType.RADIO_POWER_CHANGED,
                EventType.REGISTRATION_STATE,
                EventType.GENERIC,
            ),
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

/**
 * Finds the moment when a SIM is ready again: registered on a network after it was not.
 *
 * - A registration event of a SIM slot with a registered state (home or roaming) after a state that
 *   was not registered gives one [TriggerCause.PHONE_READY] request for that slot.
 * - A modem restart or crash, a radio that goes off and a SIM change of every slot mark every slot
 *   as not ready, also the slots that sent no registration event yet: the phone process loads each
 *   SIM again after them, and its tracker can start over with a registered state.
 * - A SIM change of one slot marks that slot as not ready.
 * - The first registered state of a slot after the start, with no restart or change before it, gives
 *   no request: the boot pass checks every SIM at the start.
 * - Connection states (connected, idle, disconnected) and an unspecified state change nothing.
 *
 * It keeps no time and no timer: each request comes from one event. It is not safe for concurrent
 * calls; [BusTriggerSource] calls it from one collector.
 */
class PhoneReadyTracker {
    /** The ready state of each slot that sent an event: true registered, false not registered. */
    private val ready = HashMap<Int, Boolean>()

    /** True after a restart or a change of every slot: a slot with no state yet counts as not ready. */
    private var unseenNotReady = false

    /** The request that [event] gives, or null. */
    fun onEvent(event: NormalizedEvent): ReconcileTrigger? {
        event.modem_crash?.let {
            allNotReady()
            return null
        }
        event.radio_power_changed?.let { power ->
            if (!power.radio_on || power.airplane_mode) allNotReady()
            return null
        }
        event.sim_changed?.let {
            if (event.sim < 0) allNotReady() else ready[event.sim] = false
            return null
        }
        val registration = event.registration_state ?: return null
        val slot = event.sim
        if (slot < 0) return null
        return when {
            !registration.sim_present || registration.state in NOT_REGISTERED -> {
                ready[slot] = false
                null
            }
            registration.state in REGISTERED -> {
                val before = ready[slot] ?: !unseenNotReady
                ready[slot] = true
                if (before) null else ReconcileTrigger(TriggerCause.PHONE_READY, SimSlot(slot))
            }
            else -> null
        }
    }

    private fun allNotReady() {
        for (slot in ready.keys) ready[slot] = false
        unseenNotReady = true
    }

    private companion object {
        val REGISTERED: Set<RegistrationState.State> = setOf(
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
        )

        val NOT_REGISTERED: Set<RegistrationState.State> = setOf(
            RegistrationState.State.STATE_SEARCHING,
            RegistrationState.State.STATE_DENIED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_DEREGISTERED,
        )
    }
}
