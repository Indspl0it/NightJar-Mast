package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.Frame
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.Source
import org.junit.Test

class BridgeClientGuardAndCursorTest {

    @Test
    fun resumePointSurvivesANewClient() = runBridgeTest {
        val bridge = FakeBridge()
        val store = MemoryCursorStore()
        val first = newClient(bridge, cursorStore = store)
        val (firstCollector, firstEvents) = collectEvents(first)
        first.start()
        try {
            first.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            bridge.addEvents(5)
            eventually { firstEvents.size == 5 }
            eventually { store.value == 6L }
        } finally {
            first.stop()
            firstCollector.cancel()
        }

        // Events while no app process runs stay in the ring.
        bridge.addEvents(3)
        val second = newClient(bridge, cursorStore = store)
        val (secondCollector, secondEvents) = collectEvents(second)
        second.start()
        try {
            second.awaitUp()
            eventually { secondEvents.size == 3 }
            assertThat(secondEvents.ringSeqs()).containsExactly(6L, 7L, 8L).inOrder()
            assertThat(bridge.receivedOf { it.subscribe }.last().from_seq).isEqualTo(6L)
            assertThat(second.stats.value.clientGapMarkers).isEqualTo(0L)
            eventually { store.value == 9L }
        } finally {
            second.stop()
            secondCollector.cancel()
        }
    }

    @Test
    fun noResumePointWithAFilledRingGivesOneGapMarkerWithUnknownStart() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.addEvents(4)
        val client = newClient(bridge, cursorStore = MemoryCursorStore())
        val (collector, events) = collectEvents(client)
        client.start()
        try {
            client.awaitUp()
            eventually { events.size == 1 }
            val marker = events.single()
            assertThat(marker.source).isEqualTo(Source.SOURCE_APP)
            assertThat(marker.monitoring_gap?.start_elapsed_ns).isEqualTo(0L)
            assertThat(marker.monitoring_gap?.reason).isEqualTo(MonitoringGap.Reason.REASON_APP_KILLED)
            assertThat(bridge.receivedOf { it.subscribe }.single().from_seq).isEqualTo(5L)
        } finally {
            client.stop()
            collector.cancel()
        }
    }

    @Test
    fun idZeroErrorThatIsNotAboutConfigureKeepsTheSession() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            bridge.send(
                Frame(
                    command_result = CommandResult(
                        id = 0L,
                        status = CommandResult.Status.STATUS_ERROR,
                        error_code = "invalid_id",
                    ),
                ),
            )
            eventually { client.stats.value.ignoredFrames >= 1L }
            assertThat(client.health.value.state).isEqualTo(BridgeState.UP)
        } finally {
            client.stop()
        }
    }
}
