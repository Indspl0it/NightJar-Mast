package dev.nightjar.mast.enforcement.mechanisms.rootbinder

/**
 * Waits for the radio power state of a SIM slot from the phone's service state events. There is no
 * polling: the answer comes from an event or from the request timeout.
 */
interface RadioStateWaiter {
    /**
     * True when the radio of [slot] is on and false when it is off, as the last event said, after the
     * radio reached the wanted state [on] or [timeoutMs] passed. Null when no event could be read.
     */
    suspend fun awaitRadio(slot: Int, on: Boolean, timeoutMs: Long): Boolean?
}
