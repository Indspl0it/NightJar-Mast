package dev.nightjar.mast.app.wiring.callcontext

import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The one call context of the app. It folds two inputs into one [CallActivity] for the whole phone
 * (see [CallFold]):
 * - the framework call state of every subscription, from [callStates];
 * - the call-state events on the [bus], when a source publishes them. A source that knows the call
 *   type marks an emergency call on its event.
 *
 * The state is [CallActivity.EMERGENCY_CALL] while a call is active and a bus call is marked as an
 * emergency call. The publisher of the call events asks the root helper once for each call event and
 * sets the mark on the event (see [PublishingCallStateSource]). Once a call episode is an emergency
 * call, it stays one until the last call ends, so a later event without the mark cannot make the
 * call look normal in the middle of it. Until the mark arrives, the state is [CallActivity.CALL],
 * which makes the same changes wait.

 * It only reads. It never changes, delays or blocks a call. The framework registration also
 * publishes each call change on the bus for the detectors.
 *
 * Failures: a framework registration that fails is logged and tried again at the next [resume]
 * event (for example the app comes to the foreground after the user granted the phone permission).
 * A bus subscription that fails drops the bus readings and is tried again at the next [resume]
 * event. No timer runs. While no source has a reading, nothing says that a call is active, so the
 * state is [CallActivity.IDLE].
 *
 * [start] begins the work and is safe to call more than once.
 */
class LiveCallContext(
    private val scope: CoroutineScope,
    private val bus: EventBus,
    private val callStates: CallStateSource,
    private val resume: ResumeSignal,
) : CallContext {
    private val lock = Any()
    private val fold = CallFold()
    private val activity = MutableStateFlow(CallActivity.IDLE)
    private val started = AtomicBoolean(false)
    private val endedFlow = MutableSharedFlow<Unit>(extraBufferCapacity = ENDED_BUFFER)
    private var emergencyEpisode = false

    override val state: StateFlow<CallActivity> = activity.asStateFlow()

    override val ended: SharedFlow<Unit> = endedFlow.asSharedFlow()

    /** Starts the two inputs in [scope]. A second call does nothing. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch { busLoop() }
        scope.launch { frameworkLoop() }
    }

    private suspend fun busLoop() {
        resume.runOnEachEvent(
            onFailure = { e ->
                NjLog.w(TAG, "The call events of the bus cannot be read. The context waits for the next event.", e)
            },
        ) {
            try {
                bus.events(FILTER).collect { event ->
                    val call = event.call_state_changed ?: return@collect
                    update { it.onBus(event.sim, call) }
                }
            } finally {
                // The flow ended or failed: its readings are old now.
                update { it.onBusLost() }
            }
        }
    }

    private suspend fun frameworkLoop() {
        resume.runOnEachEvent(
            onFailure = { e ->
                NjLog.w(TAG, "The framework call state cannot be read. The context waits for the next event.", e)
            },
        ) {
            // A failed registration throws and ends the try. A good one stays until the scope ends.
            val registration = callStates.register { key, callState -> update { it.onFramework(key, callState) } }
            try {
                awaitCancellation()
            } finally {
                registration.close()
                update { it.onFrameworkLost() }
            }
        }
    }

    /** Applies one input under the lock and publishes the new state. Listeners can run on any thread. */
    private fun update(change: (CallFold) -> Unit) {
        synchronized(lock) {
            change(fold)
            val was = activity.value
            val now = verdict()
            activity.value = now
            // The end is an event of its own, so a call that is too short for a collector of the state
            // to see still gives its pass. The buffer holds ended values until the collector runs.
            if (was != CallActivity.IDLE && now == CallActivity.IDLE) endedFlow.tryEmit(Unit)
        }
    }

    /** The activity now. Under [lock]. */
    private fun verdict(): CallActivity {
        if (!fold.busy()) {
            emergencyEpisode = false
            return CallActivity.IDLE
        }
        if (!emergencyEpisode) emergencyEpisode = fold.busEmergency()
        return if (emergencyEpisode) CallActivity.EMERGENCY_CALL else CallActivity.CALL
    }

    private companion object {
        const val TAG: String = "CallContext"

        /** Ends that wait for a slow collector. A phone cannot end more calls than this in one moment. */
        const val ENDED_BUFFER: Int = 16

        val FILTER = EventFilter(types = setOf(EventType.CALL_STATE_CHANGED))
    }
}
