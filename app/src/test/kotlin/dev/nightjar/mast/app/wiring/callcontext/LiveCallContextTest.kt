package dev.nightjar.mast.app.wiring.callcontext

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.service.control.CallActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveCallContextTest {

    /** A bus that delivers what the test sends. [failNext] makes the next subscription throw. */
    private class TestBus : EventBus {
        private val flow = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 64)
        var failNext = false
        var subscriptions = 0

        override suspend fun publish(events: List<NormalizedEvent>) {
            events.forEach { flow.emit(it) }
        }

        override fun tryPublish(event: NormalizedEvent): Boolean = flow.tryEmit(event)

        override fun events(filter: EventFilter): Flow<NormalizedEvent> {
            subscriptions += 1
            if (failNext) {
                failNext = false
                return flow { throw IllegalStateException("synthetic bus failure") }
            }
            return flow.filter { filter.matches(it) }
        }

        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }

    /** A framework source the test drives. [failures] makes that many registrations throw first. */
    private class TestCallStates(var failures: Int = 0) : CallStateSource {
        var listener: ((Int, CallState?) -> Unit)? = null
        var registrations = 0
        var closed = 0

        override fun register(listener: (key: Int, state: CallState?) -> Unit): Registration {
            registrations += 1
            if (failures > 0) {
                failures -= 1
                throw SecurityException("synthetic missing permission")
            }
            this.listener = listener
            return Registration { closed += 1 }
        }

        fun send(key: Int, state: CallState?) {
            listener?.invoke(key, state)
        }
    }

    private class Rig(
        test: TestScope,
        val callStates: TestCallStates = TestCallStates(),
        val bus: TestBus = TestBus(),
        val resume: ResumeSignal = ResumeSignal(),
    ) {
        val context = LiveCallContext(test.backgroundScope, bus, callStates, resume)
    }

    private fun busCall(sim: Int, state: CallStateChanged.State, emergency: Boolean = false) = NormalizedEvent(
        sim = sim,
        confidence = Confidence.CONFIDENCE_HIGH,
        call_state_changed = CallStateChanged(state = state, emergency = emergency),
    )

    @Test
    fun startsIdleAndReadsAFirstReading() = runTest {
        val rig = Rig(this)
        assertThat(rig.context.state.value).isEqualTo(CallActivity.IDLE)
        rig.context.start()
        runCurrent()
        rig.callStates.send(-1, CallState.OFFHOOK)
        assertThat(rig.context.state.value).isEqualTo(CallActivity.CALL)
    }

    @Test
    fun aNormalCallIsACallUntilItEnds() = runTest {
        val rig = Rig(this)
        rig.context.start()
        runCurrent()
        rig.callStates.send(-1, CallState.IDLE)

        rig.context.state.test {
            assertThat(awaitItem()).isEqualTo(CallActivity.IDLE)
            rig.callStates.send(-1, CallState.RINGING)
            assertThat(awaitItem()).isEqualTo(CallActivity.CALL)
            rig.callStates.send(-1, CallState.OFFHOOK)
            expectNoEvents()
            rig.callStates.send(-1, CallState.IDLE)
            assertThat(awaitItem()).isEqualTo(CallActivity.IDLE)
        }
    }

    @Test
    fun theEmergencyMarkThatComesAfterTheCallStartedRaisesTheCallAndStaysUntilItEnds() = runTest {
        val rig = Rig(this)
        rig.context.start()
        runCurrent()

        // The framework call state comes first, so the call counts at once. The mark follows.
        rig.callStates.send(-1, CallState.OFFHOOK)
        assertThat(rig.context.state.value).isEqualTo(CallActivity.CALL)
        rig.bus.tryPublish(busCall(0, CallStateChanged.State.STATE_DIALING, emergency = true))
        runCurrent()
        assertThat(rig.context.state.value).isEqualTo(CallActivity.EMERGENCY_CALL)

        // A later event without the mark does not make the call look normal.
        rig.bus.tryPublish(busCall(0, CallStateChanged.State.STATE_ACTIVE, emergency = false))
        runCurrent()
        assertThat(rig.context.state.value).isEqualTo(CallActivity.EMERGENCY_CALL)

        rig.callStates.send(-1, CallState.IDLE)
        rig.bus.tryPublish(busCall(0, CallStateChanged.State.STATE_DISCONNECTED, emergency = true))
        runCurrent()
        assertThat(rig.context.state.value).isEqualTo(CallActivity.IDLE)

        // The next call starts as a normal call again.
        rig.callStates.send(-1, CallState.OFFHOOK)
        assertThat(rig.context.state.value).isEqualTo(CallActivity.CALL)
    }

    @Test
    fun eachEndOfTheLastCallGivesOneEndedEvent() = runTest {
        val rig = Rig(this)
        rig.context.start()
        runCurrent()
        var ends = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.context.ended.collect { ends++ } }

        rig.callStates.send(-1, CallState.OFFHOOK)
        rig.callStates.send(-1, CallState.RINGING)
        assertThat(ends).isEqualTo(0)
        rig.callStates.send(-1, CallState.IDLE)
        rig.callStates.send(-1, CallState.OFFHOOK)
        rig.callStates.send(-1, CallState.IDLE)

        assertThat(ends).isEqualTo(2)
    }

    @Test
    fun aBusCallThatIsMarkedAsAnEmergencyCallIsAnEmergencyCall() = runTest {
        val rig = Rig(this)
        rig.context.start()
        runCurrent()

        rig.bus.tryPublish(busCall(0, CallStateChanged.State.STATE_ACTIVE, emergency = true))
        runCurrent()
        assertThat(rig.context.state.value).isEqualTo(CallActivity.EMERGENCY_CALL)

        rig.bus.tryPublish(busCall(0, CallStateChanged.State.STATE_DISCONNECTED, emergency = true))
        runCurrent()
        assertThat(rig.context.state.value).isEqualTo(CallActivity.IDLE)
    }

    @Test
    fun busCallEventsCount() = runTest {
        val rig = Rig(this)
        rig.context.start()
        runCurrent()

        rig.bus.tryPublish(busCall(0, CallStateChanged.State.STATE_ACTIVE))
        runCurrent()
        assertThat(rig.context.state.value).isEqualTo(CallActivity.CALL)

        rig.bus.tryPublish(busCall(0, CallStateChanged.State.STATE_DISCONNECTED))
        runCurrent()
        assertThat(rig.context.state.value).isEqualTo(CallActivity.IDLE)
    }

    @Test
    fun aFailedRegistrationIsTriedAgainOnlyAtTheNextResumeEvent() = runTest {
        val rig = Rig(this, callStates = TestCallStates(failures = 1))
        rig.context.start()
        runCurrent()
        assertThat(rig.callStates.registrations).isEqualTo(1)
        // No reading says that a call is active.
        assertThat(rig.context.state.value).isEqualTo(CallActivity.IDLE)

        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(rig.callStates.registrations).isEqualTo(1)

        rig.resume.fire()
        runCurrent()
        rig.callStates.send(-1, CallState.IDLE)

        assertThat(rig.callStates.registrations).isEqualTo(2)
        assertThat(rig.context.state.value).isEqualTo(CallActivity.IDLE)
    }

    @Test
    fun aFailedBusSubscriptionIsTriedAgainOnlyAtTheNextResumeEvent() = runTest {
        val bus = TestBus().apply { failNext = true }
        val rig = Rig(this, bus = bus)
        rig.context.start()
        runCurrent()
        assertThat(bus.subscriptions).isEqualTo(1)

        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(bus.subscriptions).isEqualTo(1)

        rig.resume.fire()
        runCurrent()
        bus.tryPublish(busCall(1, CallStateChanged.State.STATE_DIALING))
        runCurrent()

        assertThat(bus.subscriptions).isEqualTo(2)
        assertThat(rig.context.state.value).isEqualTo(CallActivity.CALL)
    }

    @Test
    fun startTwiceRegistersOnce() = runTest {
        val rig = Rig(this)
        rig.context.start()
        rig.context.start()
        runCurrent()

        assertThat(rig.callStates.registrations).isEqualTo(1)
        assertThat(rig.bus.subscriptions).isEqualTo(1)
    }

    @Test
    fun aRegistrationIsClosedWhenTheScopeEnds() = runTest {
        val callStates = TestCallStates()
        val job = Job()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + job)
        val context = LiveCallContext(scope, TestBus(), callStates, ResumeSignal())
        context.start()
        runCurrent()
        callStates.send(-1, CallState.IDLE)
        assertThat(context.state.value).isEqualTo(CallActivity.IDLE)

        job.cancel()
        runCurrent()

        assertThat(callStates.closed).isEqualTo(1)
    }
}
