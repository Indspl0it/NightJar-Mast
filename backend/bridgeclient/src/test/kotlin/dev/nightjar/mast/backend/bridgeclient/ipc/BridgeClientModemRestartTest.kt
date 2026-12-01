package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.ModemCrash.ModemState
import nightjar.contract.v1.ModemRestartEntry
import nightjar.contract.v1.ModemRestartRecord
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test

class BridgeClientModemRestartTest {
    private val generation = 77L

    private fun entry(wallMs: Long, afterCrash: Boolean) = ModemRestartEntry(
        elapsed_ns = 50_000_000_000L,
        wall_ms = wallMs,
        crash_ts_elapsed_ns = if (afterCrash) 48_000_000_000L else 0L,
        after_crash = afterCrash,
    )

    private fun record(count: Long, vararg entries: ModemRestartEntry) =
        ModemRestartRecord(generation = generation, count = count, recent = entries.toList())

    private fun modemEvent(seq: Long, from: ModemState, to: ModemState, count: Long) = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = seq,
        sim = -1,
        source = Source.SOURCE_SYSFS,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "qualcomm",
        modem_crash = ModemCrash(
            from_state = from,
            to_state = to,
            restart_generation = generation,
            restart_count = count,
        ),
    )

    private fun List<NormalizedEvent>.restarts(): List<NormalizedEvent> =
        filter { ModemRestarts.isRestart(it.modem_crash ?: return@filter false) }

    @Test
    fun restartsThatCameOnANewRingReachTheBusOnceWithTheirRealTime() = runBridgeTest {
        val bridge = FakeBridge()
        val cursor = MemoryCursorStore()
        val marks = MemoryMarkStore()
        bridge.modemRestarts = record(1L, entry(1_000L, afterCrash = false))
        bridge.addEvents(2)

        // The first app process sees the bridge once. The record is its baseline.
        val first = newClient(bridge, cursorStore = cursor, restartLedger = ModemRestartLedger(marks))
        val (firstCollector, _) = collectEvents(first)
        first.start()
        try {
            first.awaitUp()
            eventually { cursor.value == 3L }
        } finally {
            first.stop()
            firstCollector.cancel()
        }

        // The bridge restarts with a new ring and two modem restarts that the app never saw. A real
        // event of the second one is in the new ring.
        bridge.resetRing()
        bridge.modemRestarts = record(
            3L,
            entry(1_000L, afterCrash = false),
            entry(2_000L, afterCrash = true),
            entry(3_000L, afterCrash = false),
        )
        bridge.addEvent { modemEvent(it, ModemState.MODEM_STATE_OFFLINE, ModemState.MODEM_STATE_RUNNING, 3L) }

        val ledger = ModemRestartLedger(marks)
        val second = newClient(bridge, cursorStore = cursor, restartLedger = ledger)
        val (secondCollector, events) = collectEvents(second)
        second.start()
        try {
            second.awaitUp()
            eventually { events.count { it.modem_crash != null } >= 3 }
            val modem = events.filter { it.modem_crash != null }
            // Restart 2 after a crash gives a crash event and a restart event. Restart 3 gives one
            // restart event, and the real event of restart 3 from the ring is dropped.
            assertThat(modem.map { it.modem_crash!!.to_state }).containsExactly(
                ModemState.MODEM_STATE_CRASHED,
                ModemState.MODEM_STATE_RUNNING,
                ModemState.MODEM_STATE_RUNNING,
            ).inOrder()
            assertThat(modem.restarts().map { it.ts_wall_ms }).containsExactly(2_000L, 3_000L).inOrder()
            assertThat(modem.restarts().map { it.modem_crash!!.restart_count }).containsExactly(2L, 3L).inOrder()
            assertThat(modem.all { it.source == Source.SOURCE_APP && it.sim == -1 }).isTrue()
            assertThat(ledger.total()).isEqualTo(2L)
        } finally {
            second.stop()
            secondCollector.cancel()
        }
    }

    @Test
    fun aRestartSeenLiveIsNotMadeAgainAtTheNextConnection() = runBridgeTest {
        val bridge = FakeBridge()
        val cursor = MemoryCursorStore()
        val marks = MemoryMarkStore()
        bridge.modemRestarts = record(0L)
        val ledger = ModemRestartLedger(marks)

        val first = newClient(bridge, cursorStore = cursor, restartLedger = ledger)
        val (firstCollector, firstEvents) = collectEvents(first)
        first.start()
        try {
            first.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            bridge.addEvent { modemEvent(it, ModemState.MODEM_STATE_CRASHED, ModemState.MODEM_STATE_RUNNING, 1L) }
            eventually { firstEvents.any { it.modem_crash != null } }
            eventually { ledger.total() == 1L }
            // The event is acknowledged, so the next connection does not replay it.
            eventually { cursor.value == 2L }
        } finally {
            first.stop()
            firstCollector.cancel()
        }

        // The record now says one restart. The app saw it live, and the stream resumes.
        bridge.modemRestarts = record(1L, entry(1_000L, afterCrash = true))
        val second = newClient(bridge, cursorStore = cursor, restartLedger = ModemRestartLedger(marks))
        val (secondCollector, secondEvents) = collectEvents(second)
        second.start()
        try {
            second.awaitUp()
            eventually { bridge.received.count { it.subscribe != null } >= 2 }
            assertThat(secondEvents.filter { it.modem_crash != null }).isEmpty()
            assertThat(second.stats.value.clientGapMarkers).isEqualTo(0L)
        } finally {
            second.stop()
            secondCollector.cancel()
        }
        assertThat(ModemRestartLedger(marks).total()).isEqualTo(1L)
    }

    @Test
    fun aBridgeWithoutARecordMakesNoRestartEvents() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.addEvents(3)
        val client = newClient(bridge, cursorStore = MemoryCursorStore())
        val (collector, events) = collectEvents(client)
        client.start()
        try {
            client.awaitUp()
            eventually { events.size == 1 }
            assertThat(events.single().monitoring_gap).isNotNull()
            assertThat(events.filter { it.modem_crash != null }).isEmpty()
        } finally {
            client.stop()
            collector.cancel()
        }
    }

    @Test
    fun restartsWithoutAResumePointAreMadeFromTheRecordAfterTheBaseline() = runBridgeTest {
        val bridge = FakeBridge()
        val marks = MemoryMarkStore(ModemRestartMark(generation, 1L, 1L))
        bridge.modemRestarts = record(2L, entry(1_000L, afterCrash = false), entry(2_000L, afterCrash = false))
        bridge.addEvents(4)
        val ledger = ModemRestartLedger(marks)

        // No stored resume point and a filled ring: the events of the ring are skipped.
        val client = newClient(bridge, cursorStore = MemoryCursorStore(), restartLedger = ledger)
        val (collector, events) = collectEvents(client)
        client.start()
        try {
            client.awaitUp()
            eventually { events.count { it.modem_crash != null } >= 1 }
            assertThat(events.restarts().map { it.ts_wall_ms }).containsExactly(2_000L)
            assertThat(ledger.total()).isEqualTo(2L)
        } finally {
            client.stop()
            collector.cancel()
        }
    }
}
