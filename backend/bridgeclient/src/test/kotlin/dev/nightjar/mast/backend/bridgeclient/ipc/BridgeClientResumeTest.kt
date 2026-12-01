package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.EventBatch
import nightjar.contract.v1.Frame
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.Source
import org.junit.Test

class BridgeClientResumeTest {

    // The client waits for an event after a loss, so the test can change the ring while the client
    // is away and then ends the wait with reconnectNow.
    private val resumeTimings = fastTimings

    @Test
    fun reconnectResumesAfterTheLastAcknowledgedBatchWithoutDuplicates() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge, timings = resumeTimings)
        val (collector, events) = collectEvents(client)
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            bridge.addEvents(10)
            eventually { events.size == 10 }

            bridge.kill()
            client.awaitHealth { it.state == BridgeState.DOWN }
            // Events that arrive while the client is away stay in the ring.
            bridge.addEvents(5)
            client.reconnectNow()
            client.awaitUp()
            eventually { events.size == 15 }

            assertThat(events.ringSeqs()).containsExactlyElementsIn((1L..15L).toList()).inOrder()
            assertThat(bridge.receivedOf { it.subscribe }.map { it.from_seq }).containsExactly(0L, 11L).inOrder()
            val stats = client.stats.value
            assertThat(stats.duplicateBatches).isEqualTo(0L)
            assertThat(stats.unexplainedSkippedSeqs).isEqualTo(0L)
            assertThat(stats.gapMarkers).isEqualTo(0L)
        } finally {
            client.stop()
            collector.cancel()
        }
    }

    @Test
    fun eventsTheRingLostArriveAsOneGapMarkerInsteadOfASilentSkip() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge, timings = resumeTimings)
        val (collector, events) = collectEvents(client)
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            bridge.addEvents(5)
            eventually { events.size == 5 }

            bridge.kill()
            client.awaitHealth { it.state == BridgeState.DOWN }
            bridge.addEvents(10)
            // The ring overwrote events 6 to 9 while the client was away.
            bridge.evictBefore(10L)
            client.reconnectNow()
            client.awaitUp()
            eventually { events.size == 12 }

            assertThat(events.ringSeqs())
                .containsExactly(1L, 2L, 3L, 4L, 5L, -1L, 10L, 11L, 12L, 13L, 14L, 15L)
                .inOrder()
            val marker = events[5]
            assertThat(marker.source).isEqualTo(Source.SOURCE_BRIDGE)
            assertThat(marker.monitoring_gap?.reason).isEqualTo(MonitoringGap.Reason.REASON_RING_OVERFLOW)
            val stats = client.stats.value
            assertThat(stats.gapMarkers).isEqualTo(1L)
            // The only skipped range is the one that the marker reports.
            assertThat(stats.unexplainedSkippedSeqs).isEqualTo(0L)
            assertThat(stats.duplicateBatches).isEqualTo(0L)
        } finally {
            client.stop()
            collector.cancel()
        }
    }

    @Test
    fun bridgeKilledInTheMiddleOfABatchLosesAndRepeatsNothing() = runBridgeTest {
        val bridge = FakeBridge().apply { batchSize = 4 }
        val client = newClient(bridge, timings = resumeTimings)
        val (collector, events) = collectEvents(client)
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            // One complete batch (1 to 4), then half of the second frame, then the bridge dies.
            bridge.killAfterBatches = 1
            bridge.addEvents(8)
            val down = client.awaitHealth { it.state == BridgeState.DOWN }
            assertThat(down.reason).isEqualTo(BridgeReasons.SOCKET_CLOSED)
            client.reconnectNow()
            client.awaitUp()
            eventually { events.size == 8 }

            assertThat(events.ringSeqs()).containsExactlyElementsIn((1L..8L).toList()).inOrder()
            assertThat(bridge.receivedOf { it.subscribe }.map { it.from_seq }).containsExactly(0L, 5L).inOrder()
            assertThat(client.stats.value.duplicateBatches).isEqualTo(0L)
        } finally {
            client.stop()
            collector.cancel()
        }
    }

    @Test
    fun newRingAfterABridgeRestartGivesOneClientGapMarker() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge, timings = resumeTimings)
        val (collector, events) = collectEvents(client)
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            bridge.addEvents(6)
            eventually { events.size == 6 }

            bridge.kill()
            client.awaitHealth { it.state == BridgeState.DOWN }
            // The bridge starts with a new ring whose numbers start at 1 again.
            bridge.resetRing()
            bridge.addEvents(2)
            client.reconnectNow()
            client.awaitUp()
            eventually { events.size == 9 }

            assertThat(events.ringSeqs()).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, -1L, 1L, 2L).inOrder()
            val marker = events[6]
            assertThat(marker.source).isEqualTo(Source.SOURCE_APP)
            assertThat(marker.monitoring_gap?.reason).isEqualTo(MonitoringGap.Reason.REASON_BRIDGE_DOWN)
            assertThat(marker.monitoring_gap?.start_elapsed_ns).isNotEqualTo(0L)
            // From 0: the oldest event of the new ring.
            assertThat(bridge.receivedOf { it.subscribe }.map { it.from_seq }).containsExactly(0L, 0L).inOrder()
            assertThat(client.stats.value.clientGapMarkers).isEqualTo(1L)
        } finally {
            client.stop()
            collector.cancel()
        }
    }

    @Test
    fun repeatedBatchIsDroppedAndCounted() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge, timings = resumeTimings)
        val (collector, events) = collectEvents(client)
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            bridge.addEvents(3)
            eventually { events.size == 3 }
            // A faulty bridge sends the same batch again.
            bridge.send(
                Frame(
                    event_batch = EventBatch(
                        first_seq = 1L,
                        last_seq = 3L,
                        events = listOf(FakeBridge.event(1L), FakeBridge.event(2L), FakeBridge.event(3L)),
                    ),
                ),
            )
            eventually { client.stats.value.duplicateBatches == 1L }
            bridge.addEvents(1)
            eventually { events.size == 4 }
            assertThat(events.ringSeqs()).containsExactly(1L, 2L, 3L, 4L).inOrder()
        } finally {
            client.stop()
            collector.cancel()
        }
    }
}
