package dev.nightjar.mast.app.wiring.readers

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.EventDao
import nightjar.contract.v1.RegistrationState

/** The times when a SIM lost service, in a range. A SIM that has no row gives none. */
typealias ServiceLossTimes = suspend (sim: SimSlot, fromMs: Long, toMs: Long) -> List<Long>

/**
 * Finds the times when a SIM went from service to no service, from the stored registration events.
 *
 * A loss is the first registration event with a state without service after a state with service
 * (or after nothing). More reports without service give no second loss; the next loss needs service
 * in between. A state that is unknown or not set changes nothing.
 */
object ServiceLosses {
    /** The body type of a registration event in the events table. */
    const val REGISTRATION_TYPE: Int = 17

    /** The loss times in [states], which are (time, state) pairs in time order. */
    fun lossTimes(states: List<Pair<Long, RegistrationState.State>>): List<Long> {
        val losses = ArrayList<Long>()
        var inService: Boolean? = null
        for ((atMs, state) in states) {
            val now = when (state) {
                RegistrationState.State.STATE_REGISTERED_HOME,
                RegistrationState.State.STATE_REGISTERED_ROAMING,
                RegistrationState.State.STATE_CONNECTED,
                RegistrationState.State.STATE_IDLE,
                -> true
                RegistrationState.State.STATE_SEARCHING,
                RegistrationState.State.STATE_DENIED,
                RegistrationState.State.STATE_LIMITED_SERVICE,
                RegistrationState.State.STATE_EMERGENCY_ONLY,
                RegistrationState.State.STATE_NO_SERVICE,
                RegistrationState.State.STATE_DEREGISTERED,
                RegistrationState.State.STATE_DISCONNECTED,
                -> false
                RegistrationState.State.STATE_UNSPECIFIED -> continue
            }
            if (!now && inService != false) losses += atMs
            inService = now
        }
        return losses
    }

    /** Reads the losses of one SIM from the events table. A payload that does not decode is skipped. */
    fun reader(events: () -> EventDao, simIdFor: suspend (SimSlot, Long) -> Long?): ServiceLossTimes =
        { sim, fromMs, toMs ->
            val ids = listOfNotNull(simIdFor(sim, fromMs), simIdFor(sim, toMs - 1)).distinct()
            val states = ids.flatMap { id ->
                events().eventsBetween(fromMs, toMs, id, setOf(REGISTRATION_TYPE))
            }.sortedBy { it.tsMs }.mapNotNull { row ->
                val state = try {
                    RegistrationState.ADAPTER.decode(row.payload.toByteArray()).state
                } catch (e: java.io.IOException) {
                    null
                }
                state?.let { row.tsMs to it }
            }
            lossTimes(states)
        }
}
