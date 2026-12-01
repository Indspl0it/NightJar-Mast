package dev.nightjar.mast.app.wiring.callcontext

import nightjar.contract.v1.CallStateChanged
import okio.ByteString

/**
 * The pure state behind [LiveCallContext]. It has no threads and no I/O: the caller serializes the
 * calls.
 *
 * Inputs:
 * - The framework call state of each subscription ([onFramework]). The key -1 is the default
 *   manager, which also covers calls without a SIM.
 * - The call-state events of the bus ([onBus]), one entry per call (SIM and call hash). A source
 *   that knows the call type (the modem call type) marks an emergency call on its event.
 *
 * A call is active when a subscription rings or is off hook (dialling, active or on hold), or when
 * a bus call is not disconnected. A call source that has given no reading yet says no call is
 * active.
 *
 * A bus call whose state is not known counts as a call until its disconnect. When the framework
 * goes from busy to idle on every subscription, the bus calls are cleared too: the framework sees
 * every call of the phone, so a bus call that missed its disconnect cannot hold the state forever.
 */
internal class CallFold {
    private val framework = HashMap<Int, CallState>()
    private var frameworkKnown = false
    private val busCalls = LinkedHashMap<BusCall, Boolean>()

    /** The bus calls dropped because more than [MAX_BUS_CALLS] were open at once. */
    var droppedBusCalls: Long = 0L
        private set

    /** Handles the framework state of subscription [key]. Null means the subscription is gone. */
    fun onFramework(key: Int, state: CallState?) {
        val wasBusy = frameworkBusy()
        if (state == null) {
            framework.remove(key)
        } else {
            if (key !in framework && framework.size >= MAX_KEYS) {
                // More subscriptions than a phone can have: keep the busy states only.
                if (state == CallState.IDLE) return
                val idleKey = framework.entries.firstOrNull { it.value == CallState.IDLE }?.key ?: return
                framework.remove(idleKey)
            }
            framework[key] = state
            frameworkKnown = true
        }
        if (wasBusy && frameworkKnown && !frameworkBusy()) busCalls.clear()
    }

    /** The framework source stopped: its readings no longer count. */
    fun onFrameworkLost() {
        framework.clear()
        frameworkKnown = false
    }

    /** Handles one call-state event of the bus for SIM index [sim]. */
    fun onBus(sim: Int, call: CallStateChanged) {
        val key = BusCall(sim, call.call_hash?.value_ ?: ByteString.EMPTY)
        if (call.state == CallStateChanged.State.STATE_DISCONNECTED) {
            busCalls.remove(key)
            return
        }
        if (key !in busCalls && busCalls.size >= MAX_BUS_CALLS) {
            // Far more open calls than a phone can have: drop the oldest and count it.
            val oldest = busCalls.keys.firstOrNull()
            if (oldest != null) {
                busCalls.remove(oldest)
                droppedBusCalls += 1
            }
        }
        busCalls[key] = call.emergency
    }

    /** The bus source stopped: its readings no longer count. */
    fun onBusLost() {
        busCalls.clear()
    }

    /** True while any call is active. */
    fun busy(): Boolean = frameworkBusy() || busCalls.isNotEmpty()

    /** True while a bus call is marked as an emergency call. */
    fun busEmergency(): Boolean = busCalls.values.any { it }

    private fun frameworkBusy(): Boolean = framework.values.any { it != CallState.IDLE }

    /** One call on the bus: the SIM index and the call hash (empty when the event has none). */
    private data class BusCall(val sim: Int, val hash: ByteString)

    companion object {
        /** More subscription keys than a phone can have. */
        const val MAX_KEYS: Int = 16

        /** More open calls than a phone can have. */
        const val MAX_BUS_CALLS: Int = 16
    }
}
