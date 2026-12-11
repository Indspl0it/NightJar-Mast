package dev.nightjar.mast.replay.engine

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.control.CallActivity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import okio.ByteString.Companion.toByteString
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReplayCallContextTest {
    private var seq = 0L

    private fun call(state: CallStateChanged.State, emergency: Boolean = false, id: Int = 1, sim: Int = 0) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = seq * 1_000_000_000L,
        sim = sim,
        source = Source.SOURCE_FW,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "test",
        call_state_changed = CallStateChanged(
            call_hash = IdHash(value_ = ByteArray(16) { id.toByte() }.toByteString()),
            direction = CallStateChanged.Direction.DIRECTION_MO,
            state = state,
            emergency = emergency,
        ),
    )

    @Test
    fun `an ordinary call is a call until it disconnects and its end is told`() = runTest {
        val context = ReplayCallContext(CallActivity.IDLE)
        val ends = mutableListOf<Unit>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { context.ended.collect { ends += it } }
        context.observe(call(CallStateChanged.State.STATE_DIALING))
        assertThat(context.state.value).isEqualTo(CallActivity.CALL)
        context.observe(call(CallStateChanged.State.STATE_ACTIVE))
        assertThat(context.state.value).isEqualTo(CallActivity.CALL)
        assertThat(ends).isEmpty()
        context.observe(call(CallStateChanged.State.STATE_DISCONNECTED))
        assertThat(context.state.value).isEqualTo(CallActivity.IDLE)
        assertThat(ends).hasSize(1)
        // A second hang-up with no open call tells nothing.
        context.observe(call(CallStateChanged.State.STATE_DISCONNECTED))
        assertThat(ends).hasSize(1)
        collector.cancel()
    }

    @Test
    fun `an emergency episode stays one until the last call ends, on any SIM`() {
        val context = ReplayCallContext(CallActivity.IDLE)
        context.observe(call(CallStateChanged.State.STATE_DIALING, emergency = true, id = 1, sim = 1))
        assertThat(context.state.value).isEqualTo(CallActivity.EMERGENCY_CALL)
        // A second call without the mark does not make the episode look ordinary.
        context.observe(call(CallStateChanged.State.STATE_INCOMING, emergency = false, id = 2, sim = 0))
        context.observe(call(CallStateChanged.State.STATE_DISCONNECTED, emergency = true, id = 1, sim = 1))
        assertThat(context.state.value).isEqualTo(CallActivity.EMERGENCY_CALL)
        context.observe(call(CallStateChanged.State.STATE_DISCONNECTED, emergency = false, id = 2, sim = 0))
        assertThat(context.state.value).isEqualTo(CallActivity.IDLE)
        // The next ordinary call is ordinary.
        context.observe(call(CallStateChanged.State.STATE_ACTIVE, emergency = false, id = 3))
        assertThat(context.state.value).isEqualTo(CallActivity.CALL)
    }

    @Test
    fun `a recording that starts in an emergency call keeps it until that call ends`() {
        val context = ReplayCallContext(CallActivity.EMERGENCY_CALL)
        assertThat(context.state.value).isEqualTo(CallActivity.EMERGENCY_CALL)
        // Events without a call state and unknown states change nothing.
        context.observe(call(CallStateChanged.State.STATE_UNSPECIFIED).copy(call_state_changed = null))
        context.observe(call(CallStateChanged.State.STATE_UNSPECIFIED))
        assertThat(context.state.value).isEqualTo(CallActivity.EMERGENCY_CALL)
        // The hang-up of the call that was in progress when the recording started.
        context.observe(call(CallStateChanged.State.STATE_DISCONNECTED, id = 9))
        assertThat(context.state.value).isEqualTo(CallActivity.IDLE)
    }

    @Test
    fun `lost hang-ups cannot grow the open calls without bound`() {
        val context = ReplayCallContext(CallActivity.IDLE)
        for (id in 1..100) context.observe(call(CallStateChanged.State.STATE_ACTIVE, id = id))
        assertThat(context.state.value).isEqualTo(CallActivity.CALL)
        // Only the newest calls stay open: hanging them up ends the episode.
        for (id in 85..100) context.observe(call(CallStateChanged.State.STATE_DISCONNECTED, id = id))
        assertThat(context.state.value).isEqualTo(CallActivity.IDLE)
    }
}
