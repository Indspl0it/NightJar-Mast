package dev.nightjar.mast.detection.analyzers.support

import dev.nightjar.mast.core.api.service.control.CallActivity
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.NormalizedEvent

/**
 * The calls of a test, from the call-state events, as the call context of the app follows them.
 *
 * A call is open from its first known state until it disconnects. Once a call of an episode is
 * marked as an emergency call, the episode stays one until the last call ends, so a later event
 * without the mark cannot make the call look normal in the middle of it. A call without a call
 * hash counts as one call with an empty key.
 */
internal class TestCalls {
    private val open = LinkedHashSet<String>()
    private var emergencyEpisode = false

    /** True while any call is open. */
    val active: Boolean get() = open.isNotEmpty()

    /** True while the open calls are an emergency episode. */
    val emergency: Boolean get() = emergencyEpisode && open.isNotEmpty()

    /**
     * Follows one event. An event without a call state, or with a state that is not known,
     * changes nothing. Returns true when the last open call ended with this event.
     */
    fun observe(event: NormalizedEvent): Boolean {
        val call = event.call_state_changed ?: return false
        val key = call.call_hash?.value_?.hex().orEmpty()
        return when (call.state) {
            CallStateChanged.State.STATE_UNSPECIFIED -> false
            CallStateChanged.State.STATE_DISCONNECTED -> {
                val ended = open.remove(key) && open.isEmpty()
                if (open.isEmpty()) emergencyEpisode = false
                ended
            }
            CallStateChanged.State.STATE_DIALING,
            CallStateChanged.State.STATE_INCOMING,
            CallStateChanged.State.STATE_ALERTING,
            CallStateChanged.State.STATE_ACTIVE,
            CallStateChanged.State.STATE_HOLDING,
            -> {
                open.add(key)
                emergencyEpisode = emergencyEpisode || call.emergency
                false
            }
        }
    }

    /**
     * The call activity of the open calls, combined with [base] from outside the events (a fixture
     * context line, for example): the stronger of the two wins.
     */
    fun activity(base: CallActivity = CallActivity.IDLE): CallActivity = when {
        base == CallActivity.EMERGENCY_CALL || emergency -> CallActivity.EMERGENCY_CALL
        base == CallActivity.CALL || active -> CallActivity.CALL
        else -> CallActivity.IDLE
    }
}
