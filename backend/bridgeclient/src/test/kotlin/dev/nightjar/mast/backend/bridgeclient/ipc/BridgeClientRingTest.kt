package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import nightjar.contract.v1.ExtAck
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.Frame
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RingClear
import nightjar.contract.v1.RingEvents
import nightjar.contract.v1.RingReplay
import org.junit.Test

class BridgeClientRingTest {

    private fun whole() = RingReplay(version = 1, from_seq = 0L, to_seq = -1L)

    @Test
    fun ringReplayAsksOneWindowAtATimeAndDeliversEveryEventInOrder() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.addEvents(600)
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val seen = ArrayList<Long>()
            val answer = client.sendRingReplay(whole(), 10_000L) { events -> seen += events.map { it.seq } }

            assertThat(seen).containsExactlyElementsIn((1L..600L).toList()).inOrder()
            val last = (answer as BridgeReply.Answered<RingEvents>).value
            assertThat(last.status).isEqualTo(ExtStatus.EXT_STATUS_OK)
            assertThat(last.missing).isEqualTo(0L)
            val windows = bridge.receivedOf { it.ring_replay }.map { it.from_seq to it.to_seq }
            assertThat(windows).containsExactly(1L to 256L, 257L to 512L, 513L to 600L).inOrder()
        } finally {
            client.stop()
        }
    }

    @Test
    fun aStartBelowZeroReadsFromTheOldestEventAndNeverOverflows() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.addEvents(300)
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val seen = ArrayList<Long>()
            val request = RingReplay(version = 1, from_seq = Long.MIN_VALUE, to_seq = -1L)
            val answer = client.sendRingReplay(request, 10_000L) { events -> seen += events.map { it.seq } }

            assertThat(answer).isInstanceOf(BridgeReply.Answered::class.java)
            assertThat(seen).containsExactlyElementsIn((1L..300L).toList()).inOrder()
            val windows = bridge.receivedOf { it.ring_replay }.map { it.from_seq to it.to_seq }
            assertThat(windows).containsExactly(1L to 256L, 257L to 300L).inOrder()
        } finally {
            client.stop()
        }
    }

    @Test
    fun aSlowReplayConsumerDoesNotStallLiveEventBatches() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.addEvents(600)
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val (collector, live) = collectEvents(client)
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val seen = ArrayList<Long>()
            val replay = async {
                client.sendRingReplay(whole(), 20_000L) { events ->
                    entered.complete(Unit)
                    gate.await()
                    seen += events.map { it.seq }
                }
            }
            // The consumer is stuck inside its first part. New events still reach the live stream.
            entered.await()
            bridge.addEvents(5)
            eventually { live.ringSeqs().filter { it > 600L }.size == 5 }
            assertThat(live.ringSeqs().filter { it > 600L }).containsExactly(601L, 602L, 603L, 604L, 605L).inOrder()
            assertThat(replay.isCompleted).isFalse()

            gate.complete(Unit)
            val answer = replay.await()

            assertThat(answer).isInstanceOf(BridgeReply.Answered::class.java)
            // The replay ends at the newest event that the client knew when the window was asked for.
            assertThat(seen.take(600)).containsExactlyElementsIn((1L..600L).toList()).inOrder()
            collector.cancel()
        } finally {
            client.stop()
        }
    }

    @Test
    fun anEmptyRingGivesAnEmptyAnswerWithoutAskingTheBridge() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val answer = client.sendRingReplay(whole(), 2_000L) { error("no events expected") }

            assertThat((answer as BridgeReply.Answered<RingEvents>).value.last).isTrue()
            assertThat(bridge.received.none { it.ring_replay != null }).isTrue()
        } finally {
            client.stop()
        }
    }

    @Test
    fun aRefusedWindowEndsTheReplayWithItsStatusAndNoEvents() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.addEvents(10)
        bridge.ringReplayRefusal = ExtStatus.EXT_STATUS_REFUSED
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            var calls = 0
            val answer = client.sendRingReplay(whole(), 2_000L) { calls++ }

            val last = (answer as BridgeReply.Answered<RingEvents>).value
            assertThat(last.status).isEqualTo(ExtStatus.EXT_STATUS_REFUSED)
            assertThat(calls).isEqualTo(0)
            assertThat(bridge.receivedOf { it.ring_replay }).hasSize(1)
        } finally {
            client.stop()
        }
    }

    @Test
    fun aReplayCutShortByTheRingCountsTheLostEventsAsMissing() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.addEvents(100)
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            // The ring overwrote the first 40 events after the client saw the ring range.
            bridge.evictBefore(41L)
            val seen = ArrayList<Long>()
            val answer = client.sendRingReplay(whole(), 5_000L) { events -> seen += events.map { it.seq } }

            assertThat(seen).containsExactlyElementsIn((41L..100L).toList()).inOrder()
            assertThat((answer as BridgeReply.Answered<RingEvents>).value.missing).isEqualTo(40L)
        } finally {
            client.stop()
        }
    }

    @Test
    fun aPartThatNoOneWaitsForIsCountedLate() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val before = client.stats.value.lateReplies
            bridge.send(
                Frame(
                    ring_events = RingEvents(
                        request_id = 99L,
                        status = ExtStatus.EXT_STATUS_OK,
                        events = listOf(NormalizedEvent(seq = 1L)),
                        last = true,
                    ),
                ),
            )
            eventually { client.stats.value.lateReplies > before }
            assertThat(client.health.value.state).isEqualTo(BridgeState.UP)
        } finally {
            client.stop()
        }
    }

    @Test
    fun ringClearGetsTheAckWithItsIdAndTheBridgeRingIsEmptied() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.addEvents(20)
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val answer = client.sendRingClear(RingClear(version = 1, up_to_seq = -1L), 2_000L)

            val ack = (answer as BridgeReply.Answered<ExtAck>).value
            assertThat(ack.status).isEqualTo(ExtStatus.EXT_STATUS_OK)
            assertThat(ack.request_id).isEqualTo(bridge.receivedOf { it.ring_clear }.single().request_id)
            val afterwards = ArrayList<Long>()
            client.sendRingReplay(whole(), 2_000L) { events -> afterwards += events.map { it.seq } }
            assertThat(afterwards).isEmpty()
        } finally {
            client.stop()
        }
    }
}
