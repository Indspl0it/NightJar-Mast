package dev.nightjar.mast.core.api.service.control

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the phone does with calls, for the whole phone (every SIM together).
 *
 * @since apiLevel 1
 */
public enum class CallActivity {
    /** No call rings, dials, is active or is on hold on any SIM. */
    IDLE,

    /** A call rings, dials, is active or is on hold on a SIM. It is not an emergency call. */
    CALL,

    /** An emergency call rings, dials, is active or is on hold on a SIM. */
    EMERGENCY_CALL,
}

/**
 * The call context of the phone. It is read only.
 *
 * Two readers use it:
 * - the apply path of the app: while the state is not [CallActivity.IDLE], no change is applied,
 *   and the reconciler runs once when the call ends;
 * - the detector rules that declare "quiet during an emergency call".
 *
 * The state has no "not known" value. Until the first call event it is [CallActivity.IDLE]: no call
 * event means no call. The source is the call state of Android and the emergency call state that the
 * root helper reads from the call service, so NightJar keeps no emergency number list and the
 * context works in every country.
 *
 * @since apiLevel 1
 */
public interface CallContext {
    /** The call activity of the whole phone now. It starts as [CallActivity.IDLE]. */
    public val state: StateFlow<CallActivity>

    /**
     * One value for each end of the last call (the move from a busy state to [CallActivity.IDLE]).
     * It is an event, not a state: a call that is short enough for a collector to miss the busy
     * value in [state] still gives its value here. A move from a call to an emergency call is not an end.
     */
    public val ended: SharedFlow<Unit>

    /** @since apiLevel 1 */
    public companion object {
        /** The reason that a skipped change reports. */
        public const val NO_CHANGE_DURING_CALL: String = "NightJar makes no change during a call."

        /**
         * A context that is always [CallActivity.IDLE]. Only for hosts without a call source, for
         * example a tool or a test. The app binds the real source.
         */
        public val NONE: CallContext = object : CallContext {
            override val state: StateFlow<CallActivity> = MutableStateFlow(CallActivity.IDLE).asStateFlow()
            override val ended: SharedFlow<Unit> = MutableSharedFlow<Unit>().asSharedFlow()
        }
    }
}

/**
 * True while a call is active on any SIM. The one call rule: while this is true, the apply path of
 * the app makes no change. Every entry that changes the phone asks this one property.
 */
public val CallContext.blocksChanges: Boolean
    get() = state.value != CallActivity.IDLE
