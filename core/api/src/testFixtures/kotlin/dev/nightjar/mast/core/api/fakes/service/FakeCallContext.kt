package dev.nightjar.mast.core.api.fakes.service

import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A [CallContext] whose state the test sets.
 *
 * @param initial The first state. The real source also starts as [CallActivity.IDLE].
 */
public class FakeCallContext(initial: CallActivity = CallActivity.IDLE) : CallContext {
    private val stateFlow = MutableStateFlow(initial)

    private val endedFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    override val state: StateFlow<CallActivity> = stateFlow.asStateFlow()

    override val ended: SharedFlow<Unit> = endedFlow.asSharedFlow()

    /** Sets the call activity. A move from a busy state to idle also gives one [ended] value. */
    public fun set(activity: CallActivity) {
        val wasBusy = stateFlow.value != CallActivity.IDLE
        stateFlow.value = activity
        if (wasBusy && activity == CallActivity.IDLE) endedFlow.tryEmit(Unit)
    }
}
