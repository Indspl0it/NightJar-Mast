package dev.nightjar.mast.app.wiring.callcontext

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PublishingCallStateSourceTest {

    /** A bus that keeps what is published. [failing] makes each publish throw. */
    private class RecordingBus : EventBus {
        val published = mutableListOf<NormalizedEvent>()
        var failing = false

        override suspend fun publish(events: List<NormalizedEvent>) {
            if (failing) throw IllegalStateException("synthetic bus failure")
            published += events
        }

        override fun tryPublish(event: NormalizedEvent): Boolean = published.add(event)

        override fun events(filter: EventFilter): Flow<NormalizedEvent> = emptyFlow()

        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }

    /** A framework source the test drives. */
    private class TestFramework : CallStateSource {
        var listener: ((Int, CallState?) -> Unit)? = null
        var closed = 0
        var fail = false

        override fun register(listener: (key: Int, state: CallState?) -> Unit): Registration {
            if (fail) throw SecurityException("synthetic missing permission")
            this.listener = listener
            return Registration { closed += 1 }
        }

        fun send(key: Int, state: CallState?) {
            listener?.invoke(key, state)
        }
    }

    private class Setup(scope: TestScope) {
        val framework = TestFramework()
        val bus = RecordingBus()
        var wall = 1_000L
        var emergency = false
        val source = PublishingCallStateSource(
            inner = framework,
            bus = bus,
            scope = scope.backgroundScope,
            emergencyFlag = { emergency },
            slotOf = { if (it == 7) 0 else if (it == 8) 1 else -1 },
            elapsedNs = { 5_000L },
            wallMs = { wall },
        )
        val readings = mutableListOf<Pair<Int, CallState?>>()

        fun states(): List<CallStateChanged.State> = bus.published.mapNotNull { it.call_state_changed?.state }
    }

    @Test
    fun `an answered incoming call gives incoming, active and disconnected with one hash`() = runTest {
        val s = Setup(this)
        s.source.register { key, state -> s.readings += key to state }
        s.framework.send(7, CallState.IDLE)
        s.framework.send(7, CallState.RINGING)
        s.framework.send(7, CallState.OFFHOOK)
        s.framework.send(7, CallState.IDLE)
        runCurrent()

        assertThat(s.states()).containsExactly(
            CallStateChanged.State.STATE_INCOMING,
            CallStateChanged.State.STATE_ACTIVE,
            CallStateChanged.State.STATE_DISCONNECTED,
        ).inOrder()
        val calls = s.bus.published.map { it.call_state_changed!! }
        assertThat(calls.map { it.call_hash!!.value_ }.toSet()).hasSize(1)
        assertThat(calls.first().call_hash!!.value_.size).isEqualTo(16)
        assertThat(calls.map { it.direction }.toSet()).containsExactly(CallStateChanged.Direction.DIRECTION_MT)
        assertThat(s.bus.published.map { it.sim }.toSet()).containsExactly(0)
        assertThat(s.bus.published.map { it.source }.toSet()).containsExactly(Source.SOURCE_FW)
        assertThat(s.bus.published.map { it.backend }.toSet()).containsExactly("app")
        // The call context still gets every reading.
        assertThat(s.readings).hasSize(4)
    }

    @Test
    fun `an outgoing call gives dialing and disconnected, and the next call gets a new hash`() = runTest {
        val s = Setup(this)
        s.source.register { _, _ -> }
        s.framework.send(8, CallState.OFFHOOK)
        s.framework.send(8, CallState.IDLE)
        s.framework.send(8, CallState.OFFHOOK)
        runCurrent()

        assertThat(s.states()).containsExactly(
            CallStateChanged.State.STATE_DIALING,
            CallStateChanged.State.STATE_DISCONNECTED,
            CallStateChanged.State.STATE_DIALING,
        ).inOrder()
        val hashes = s.bus.published.map { it.call_state_changed!!.call_hash!!.value_ }
        assertThat(hashes[0]).isEqualTo(hashes[1])
        assertThat(hashes[2]).isNotEqualTo(hashes[0])
        assertThat(s.bus.published.first().call_state_changed!!.direction)
            .isEqualTo(CallStateChanged.Direction.DIRECTION_MO)
        assertThat(s.bus.published.map { it.sim }.toSet()).containsExactly(1)
    }

    @Test
    fun `an answer of the emergency flag marks the call, its later events and its disconnect`() = runTest {
        val s = Setup(this)
        s.source.register { key, state -> s.readings += key to state }
        s.framework.send(7, CallState.IDLE)
        s.emergency = true
        s.framework.send(7, CallState.RINGING)
        s.framework.send(7, CallState.OFFHOOK)
        runCurrent()
        // The flag clears in the middle of the call: the later events keep the mark.
        s.emergency = false
        s.framework.send(7, CallState.IDLE)
        runCurrent()

        assertThat(s.bus.published.map { it.call_state_changed?.emergency }).containsExactly(true, true, true).inOrder()
    }

    @Test
    fun `a call without an emergency answer carries no mark`() = runTest {
        val s = Setup(this)
        s.source.register { key, state -> s.readings += key to state }
        s.framework.send(7, CallState.IDLE)
        s.framework.send(7, CallState.OFFHOOK)
        s.framework.send(7, CallState.IDLE)
        runCurrent()

        assertThat(s.bus.published.map { it.call_state_changed?.emergency }).containsExactly(false, false).inOrder()
    }

    @Test
    fun `a waiting second call and repeated readings send nothing new`() = runTest {
        val s = Setup(this)
        s.source.register { _, _ -> }
        s.framework.send(7, CallState.OFFHOOK)
        s.framework.send(7, CallState.RINGING)
        s.framework.send(7, CallState.OFFHOOK)
        s.framework.send(7, CallState.OFFHOOK)
        runCurrent()

        assertThat(s.states()).containsExactly(CallStateChanged.State.STATE_DIALING)
    }

    @Test
    fun `the default manager publishes nothing, and idle without a call sends nothing`() = runTest {
        val s = Setup(this)
        s.source.register { _, _ -> }
        s.framework.send(-1, CallState.OFFHOOK)
        s.framework.send(7, CallState.IDLE)
        runCurrent()

        assertThat(s.bus.published).isEmpty()
    }

    @Test
    fun `a subscription that goes away and a closed registration end the open calls`() = runTest {
        val s = Setup(this)
        val registration = s.source.register { _, _ -> }
        s.framework.send(7, CallState.OFFHOOK)
        s.framework.send(7, null)
        s.framework.send(8, CallState.RINGING)
        registration.close()
        // A late reading of the closed registration opens nothing.
        s.framework.send(8, CallState.RINGING)
        runCurrent()

        assertThat(s.states()).containsExactly(
            CallStateChanged.State.STATE_DIALING,
            CallStateChanged.State.STATE_DISCONNECTED,
            CallStateChanged.State.STATE_INCOMING,
            CallStateChanged.State.STATE_DISCONNECTED,
        ).inOrder()
        assertThat(s.framework.closed).isEqualTo(1)
    }

    @Test
    fun `a slot that is not known gives a device-wide event`() = runTest {
        val s = Setup(this)
        s.source.register { _, _ -> }
        s.framework.send(42, CallState.RINGING)
        runCurrent()

        assertThat(s.bus.published.single().sim).isEqualTo(-1)
    }

    @Test
    fun `sequence numbers rise, also when the wall clock goes back`() = runTest {
        val s = Setup(this)
        s.source.register { _, _ -> }
        s.framework.send(7, CallState.RINGING)
        s.wall = 10L
        s.framework.send(7, CallState.OFFHOOK)
        runCurrent()

        val seqs = s.bus.published.map { it.seq }
        assertThat(seqs[0]).isEqualTo(1_000_000L)
        assertThat(seqs[1]).isGreaterThan(seqs[0])
    }

    @Test
    fun `a failing bus is logged and the next event still goes out`() = runTest {
        val s = Setup(this)
        s.source.register { _, _ -> }
        s.bus.failing = true
        s.framework.send(7, CallState.RINGING)
        runCurrent()
        s.bus.failing = false
        s.framework.send(7, CallState.IDLE)
        runCurrent()

        assertThat(s.states()).containsExactly(CallStateChanged.State.STATE_DISCONNECTED)
    }

    @Test
    fun `a registration that fails passes its error on`() = runTest {
        val s = Setup(this)
        s.framework.fail = true
        val error = runCatching { s.source.register { _, _ -> } }.exceptionOrNull()
        assertThat(error).isInstanceOf(SecurityException::class.java)
    }

    @Test
    fun `a full queue drops and counts`() = runTest {
        val s = Setup(this)
        s.source.register { _, _ -> }
        // The publisher does not run until runCurrent, so the queue fills.
        repeat(PublishingCallStateSource.QUEUE_CAPACITY + 3) {
            s.framework.send(7, CallState.RINGING)
            s.framework.send(7, CallState.IDLE)
        }
        assertThat(s.source.dropped).isAtLeast(1L)
        runCurrent()
        assertThat(s.bus.published).hasSize(PublishingCallStateSource.QUEUE_CAPACITY)
    }
}
