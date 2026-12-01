package dev.nightjar.mast.ui.protect.shield.logs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.store.EventQuery
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.entity.RawEventRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import nightjar.contract.v1.ForwardingState
import nightjar.contract.v1.LocationRequest
import nightjar.contract.v1.NormalizedEvent
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class DetectorLogModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun forwarding(at: Long, service: ForwardingState.Service, active: Boolean, ok: Boolean = true) =
        NormalizedEvent(
            sim = 0,
            ts_wall_ms = at,
            forwarding_state = ForwardingState(
                service = service,
                active = active,
                target_masked = if (active) "***0001" else "",
                result = if (ok) ForwardingState.Result.RESULT_OK else ForwardingState.Result.RESULT_ERROR,
            ),
        )

    @Test
    fun `forwarding log shows the current state per type and the history`() {
        val events = listOf(
            forwarding(1_000, ForwardingState.Service.SERVICE_CFU, active = false),
            forwarding(2_000, ForwardingState.Service.SERVICE_CFU, active = true),
            forwarding(3_000, ForwardingState.Service.SERVICE_CFB, active = true, ok = false),
            forwarding(4_000, ForwardingState.Service.SERVICE_CW, active = true),
        )
        val state = stateOf(DetectorLog.FORWARDING, events) as DetectorLogState.Forwarding
        val current = state.current.associateBy { it.kind }
        assertThat(current.getValue(ForwardingKind.ALWAYS).latest)
            .isEqualTo(ForwardingEntry(2_000, 0, ForwardingKind.ALWAYS, active = true, target = "***0001"))
        // A failed check is history, never the current state.
        assertThat(current.getValue(ForwardingKind.WHEN_BUSY).latest).isNull()
        assertThat(state.history.map { it.atMs }).containsExactly(3_000L, 2_000L, 1_000L).inOrder()
        assertThat(state.history.first().active).isNull()
    }

    @Test
    fun `location log shows who, how, emergency and answered`() {
        val events = listOf(
            NormalizedEvent(
                sim = 0,
                ts_wall_ms = 7_000,
                location_request = LocationRequest(
                    protocol = LocationRequest.Protocol.PROTOCOL_SUPL_NI,
                    requestor_type = LocationRequest.RequestorType.REQUESTOR_TYPE_CARRIER,
                    responded = false,
                ),
            ),
            NormalizedEvent(
                sim = 0,
                ts_wall_ms = 8_000,
                location_request = LocationRequest(
                    protocol = LocationRequest.Protocol.PROTOCOL_LPP_CP,
                    in_emergency_mode = true,
                    responded = true,
                ),
            ),
        )
        val state = stateOf(DetectorLog.LOCATION_REQUESTS, events) as DetectorLogState.Locations
        assertThat(state.entries).containsExactly(
            LocationEntry(8_000, 0, Requestor.NOT_KNOWN, LocationProtocol.CONTROL_PLANE, true, answered = true),
            LocationEntry(7_000, 0, Requestor.CARRIER, LocationProtocol.SUPL_NETWORK, false, answered = false),
        ).inOrder()
    }

    @Test
    fun `features map to their logs`() {
        assertThat(DetectorLog.of("call_forwarding_watchdog")).isEqualTo(DetectorLog.FORWARDING)
        assertThat(DetectorLog.of("stk_command_log")).isNull()
        assertThat(DetectorLog.of("nfw_location_log")).isEqualTo(DetectorLog.LOCATION_REQUESTS)
        assertThat(DetectorLog.of("block_2g")).isNull()
    }

    @Test
    fun `log rows are capped`() {
        val events = (1..MAX_LOG_ROWS + 5).map {
            NormalizedEvent(
                sim = 0,
                ts_wall_ms = it.toLong(),
                location_request = LocationRequest(protocol = LocationRequest.Protocol.PROTOCOL_SUPL_NI),
            )
        }
        assertThat((stateOf(DetectorLog.LOCATION_REQUESTS, events) as DetectorLogState.Locations).entries).hasSize(MAX_LOG_ROWS)
    }

    private class FakeEventStore(private val events: List<NormalizedEvent>?) : EventStore {
        var last: EventQuery? = null

        override suspend fun appendBatch(events: List<NormalizedEvent>) = error("The log never writes.")

        override suspend fun bySeqRange(fromSeq: Long, toSeq: Long, limit: Int): List<NormalizedEvent> = emptyList()

        override suspend fun query(query: EventQuery): List<NormalizedEvent> {
            last = query
            return events ?: throw IllegalStateException("broken")
        }

        override suspend fun maxSeq(): Long? = null

        override suspend fun resolveRaw(ref: RawEventRef): ByteArray? = null

        override suspend fun purgeBefore(cutoffWallMs: Long): Int = error("The log never writes.")
    }

    private val clock = Clock.fixed(Instant.ofEpochMilli(40L * 24 * 60 * 60 * 1000), ZoneOffset.UTC)

    private fun TestScope.model(store: EventStore?) = DetectorLogViewModel(store, clock).also { vm ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
    }

    @Test
    fun `view model reads one event type for the SIM and without an engine its action writes nothing`() = runTest {
        val store = FakeEventStore(listOf(forwarding(1_000, ForwardingState.Service.SERVICE_CFU, active = true)))
        val vm = model(store)
        vm.show(DetectorLog.FORWARDING, 1)
        vm.uiState.first { it.state is DetectorLogState.Forwarding }
        assertThat(store.last?.types).containsExactly(EventType.FORWARDING_STATE)
        assertThat(store.last?.sims?.map { it.index }).containsExactly(1)
        vm.onRevertForwarding()
        assertThat(vm.uiState.value.notice).isEqualTo(LogNotice.NOT_AVAILABLE_YET)
    }

    @Test
    fun `no store is not available and a store error is not known`() = runTest {
        val none = model(null)
        none.show(DetectorLog.LOCATION_REQUESTS, null)
        assertThat(none.uiState.first { it.log != null }.state).isEqualTo(DetectorLogState.NotAvailable)
        val broken = model(FakeEventStore(null))
        broken.show(DetectorLog.LOCATION_REQUESTS, null)
        assertThat(broken.uiState.first { it.state == DetectorLogState.NotKnown }.state)
            .isEqualTo(DetectorLogState.NotKnown)
    }
}
