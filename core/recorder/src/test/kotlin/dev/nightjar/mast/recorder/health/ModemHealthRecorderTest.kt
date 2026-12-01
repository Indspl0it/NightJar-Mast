package dev.nightjar.mast.recorder.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.runtime.RecorderGap
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.DecoderStats
import nightjar.contract.v1.EncryptedLogMeta
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ModemHealthRecorderTest {
    private val wallBase = 1_700_000_000_000L

    private class TestClock(private val scope: TestScope, private val wallBase: Long) : Clock {
        override fun elapsedNs(): Long = scope.testScheduler.currentTime * 1_000_000L
        override fun wallMs(): Long = wallBase + scope.testScheduler.currentTime
    }

    private class Writer : ModemHealthWriter {
        val rates = mutableListOf<List<ModemRate>>()
        val restarts = mutableListOf<ModemRestart>()
        val gaps = mutableListOf<GapRecord>()
        var fail = false

        override suspend fun writeRates(rows: List<ModemRate>) {
            if (fail) throw IOException("store closed")
            rates += rows
        }

        override suspend fun writeRestart(restart: ModemRestart) {
            if (fail) throw IOException("store closed")
            restarts += restart
        }

        override suspend fun writeGap(gap: GapRecord) {
            if (fail) throw IOException("store closed")
            gaps += gap
        }
    }

    private var seq = 0L

    private fun envelope(sim: Int = -1, elapsedNs: Long = 0L, wallMs: Long = 0L) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = elapsedNs,
        sim = sim,
        source = Source.SOURCE_BRIDGE,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "qualcomm",
        ts_wall_ms = wallMs,
    )

    private fun meta(code: Int, length: Int, count: Int = 0) =
        envelope().copy(encrypted_log_meta = EncryptedLogMeta(log_code = code, length = length, count = count))

    private fun crash(from: ModemCrash.ModemState, to: ModemCrash.ModemState, lastCell: CellKey? = null) =
        envelope().copy(
            modem_crash = ModemCrash(
                subsystem = "mss",
                from_state = from,
                to_state = to,
                devcoredump = true,
                last_cell = lastCell,
            ),
        )

    private fun cellKey(cellId: Long) =
        CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 4660, cell_id = cellId)

    private fun TestScope.recorder(writer: Writer = Writer()) =
        ModemHealthRecorder(FakeEventBus(), writer, TestClock(this, wallBase))

    @Test
    fun ratesAreOneRowPerClassWrittenAtTheStopWithNoTimer() = runTest {
        val bus = FakeEventBus()
        val writer = Writer()
        val recorder = ModemHealthRecorder(bus, writer, TestClock(this, wallBase))
        val job = launch { recorder.run() }
        runCurrent()

        bus.publish(listOf(meta(0xB0C0, 100), meta(0xB0C0, 200, count = 2), meta(0xB821, 40)))
        val stats = DecoderStats(window_ms = 1000, f3_total = 7, f3_unmatched = 2)
        bus.publish(listOf(envelope().copy(decoder_stats = stats)))
        runCurrent()

        // No timer: time alone writes nothing.
        advanceTimeBy(3_600_000L)
        assertThat(writer.rates).isEmpty()

        // The stop writes the counted rates.
        job.cancel()
        job.join()

        val rows = writer.rates.single().associateBy { it.msgClass }
        assertThat(rows.getValue("meta_0xb0c0").count).isEqualTo(3)
        assertThat(rows.getValue("meta_0xb0c0").bytes).isEqualTo(500L)
        assertThat(rows.getValue("meta_0xb821").count).isEqualTo(1)
        assertThat(rows.getValue("f3_total").count).isEqualTo(7)
        assertThat(rows.getValue("f3_unmatched").count).isEqualTo(2)
        assertThat(rows).doesNotContainKey("f3_stripped")
        assertThat(rows.values.all { it.sim == -1 && it.tsMs == wallBase }).isTrue()
    }

    @Test
    fun ratesAreWrittenAfterEachBatchOfCountedMessages() = runTest {
        val writer = Writer()
        val recorder = recorder(writer)

        repeat(ModemHealthRecorder.FLUSH_EVERY_COUNT - 1) { recorder.onEvent(meta(0xB0C0, 10)) }
        assertThat(writer.rates).isEmpty()
        recorder.onEvent(meta(0xB0C0, 10))

        assertThat(writer.rates.single().single().count).isEqualTo(ModemHealthRecorder.FLUSH_EVERY_COUNT)
    }

    @Test
    fun aMessageInANewMinuteClosesTheRowOfTheMinuteBefore() = runTest {
        val writer = Writer()
        val recorder = recorder(writer)
        val minute = 60_000L
        val first = (wallBase / minute) * minute

        recorder.onEvent(meta(0xB0C0, 10).copy(ts_wall_ms = first + 1_000L))
        recorder.onEvent(meta(0xB0C0, 10).copy(ts_wall_ms = first + 50_000L))
        assertThat(writer.rates).isEmpty()
        // The next message comes in the next minute: the first two form one row, stamped with the first message.
        recorder.onEvent(meta(0xB0C0, 10).copy(ts_wall_ms = first + minute + 2_000L))

        val row = writer.rates.flatten().single()
        assertThat(row.count).isEqualTo(2)
        assertThat(row.tsMs).isEqualTo(first + 1_000L)
    }

    @Test
    fun theNumberOfLogClassesIsBounded() = runTest {
        val writer = Writer()
        val recorder = recorder(writer)
        for (code in 0 until ModemHealthRecorder.MAX_META_CLASSES + 8) recorder.onEvent(meta(code, 10))

        recorder.flushRates()

        val rows = writer.rates.single()
        assertThat(rows.count { it.msgClass.startsWith("meta_0x") }).isEqualTo(ModemHealthRecorder.MAX_META_CLASSES)
        assertThat(rows.single { it.msgClass == RateWindow.META_OTHER }.count).isEqualTo(8)
    }

    @Test
    fun aModemCrashIsRecordedAtOnceWithTheCell() = runTest {
        val writer = Writer()
        val recorder = recorder(writer)
        val running = ModemCrash.ModemState.MODEM_STATE_RUNNING
        val crashed = ModemCrash.ModemState.MODEM_STATE_CRASHED

        recorder.onEvent(crash(running, crashed, lastCell = cellKey(256L)))
        recorder.onEvent(crash(crashed, running))

        val restart = writer.restarts.single()
        assertThat(restart.reason).isEqualTo("mss crashed, crash dump")
        assertThat(restart.cellKey).isNotNull()
        assertThat(restart.tsMs).isEqualTo(wallBase)
    }

    @Test
    fun aMadeUpRestartLinksToTheSnapshotAndShowsTheNumberWithoutAnEvent() = runTest {
        val writer = Writer()
        val recorder = recorder(writer)
        val running = ModemCrash.ModemState.MODEM_STATE_RUNNING
        val crashed = ModemCrash.ModemState.MODEM_STATE_CRASHED
        val crashEvent = crash(running, crashed)
        val restartEvent = crash(crashed, running)

        // The client made a crash and a restart event for one missed restart, and 9 more restarts
        // have no event.
        recorder.onEvent(crashEvent.copy(modem_crash = crashEvent.modem_crash!!.copy(crash_marker_seq = 33L)))
        recorder.onEvent(
            restartEvent.copy(
                modem_crash = restartEvent.modem_crash!!.copy(crash_marker_seq = 33L, unseen_restarts = 9),
            ),
        )

        // The crash row links to the snapshot. The restart row shows the number.
        assertThat(writer.restarts.map { it.crashMarkerRef }).containsExactly(33L, 33L).inOrder()
        assertThat(writer.restarts.last().reason).contains("9 earlier restarts while NightJar was not running")
        assertThat(writer.restarts.first().reason).doesNotContain("earlier restarts")
    }

    @Test
    fun aStartAfterAnUnseenStopIsARestartWithTheServingCell() = runTest {
        val writer = Writer()
        val recorder = recorder(writer)
        val serving = envelope(sim = 0).copy(cell_observed = CellObserved(cell = cellKey(512L), serving = true))
        recorder.onEvent(serving)

        recorder.onEvent(crash(ModemCrash.ModemState.MODEM_STATE_OFFLINE, ModemCrash.ModemState.MODEM_STATE_RUNNING))
        recorder.onEvent(crash(ModemCrash.ModemState.MODEM_STATE_RUNNING, ModemCrash.ModemState.MODEM_STATE_RUNNING))

        val restart = writer.restarts.single()
        assertThat(restart.reason).isEqualTo("mss restarted, crash dump")
        assertThat(restart.cellKey).contains("512")
    }

    @Test
    fun aBridgeDisconnectGivesAGapWithStartAndEnd() = runTest {
        val writer = Writer()
        val recorder = recorder(writer)
        val second = 1_000_000_000L
        // The bridge client reports the gap when it connects again, at elapsed 100 s.
        val marker = envelope(elapsedNs = 100 * second, wallMs = wallBase).copy(
            monitoring_gap = MonitoringGap(
                start_elapsed_ns = 40 * second,
                end_elapsed_ns = 100 * second,
                reason = MonitoringGap.Reason.REASON_BRIDGE_DOWN,
            ),
        )

        recorder.onEvent(marker)

        assertThat(writer.gaps.single()).isEqualTo(GapRecord(wallBase - 60_000L, wallBase, GapCauseKey.BRIDGE_DOWN))
    }

    @Test
    fun gapReasonsMapToStoreCauses() = runTest {
        val writer = Writer()
        val recorder = recorder(writer)
        val reasons = listOf(
            MonitoringGap.Reason.REASON_RING_OVERFLOW,
            MonitoringGap.Reason.REASON_BOOT_GAP,
            MonitoringGap.Reason.REASON_UNSPECIFIED,
        )
        for (reason in reasons) {
            recorder.onEvent(envelope(wallMs = wallBase).copy(monitoring_gap = MonitoringGap(reason = reason)))
        }

        assertThat(writer.gaps.map { it.cause }).containsExactly(
            GapCauseKey.BRIDGE_DOWN,
            GapCauseKey.REBOOT,
            GapCauseKey.BRIDGE_DOWN,
        ).inOrder()
        assertThat(writer.gaps.all { it.startMs <= it.endMs }).isTrue()
    }

    @Test
    fun heartbeatAndBootGapsFromTheControllerAreWritten() = runTest {
        val writer = Writer()
        val recorder = recorder(writer)

        recorder.report(RecorderGap(100L, 500L, 1L, 2L, MonitoringGap.Reason.REASON_APP_KILLED))
        recorder.report(RecorderGap(50L, 500L, null, 2L, MonitoringGap.Reason.REASON_BOOT_GAP))
        recorder.report(RecorderGap(null, 500L, null, 2L, MonitoringGap.Reason.REASON_APP_KILLED))

        assertThat(writer.gaps).containsExactly(
            GapRecord(100L, 500L, GapCauseKey.APP_KILLED),
            GapRecord(50L, 500L, GapCauseKey.REBOOT),
            GapRecord(500L, 500L, GapCauseKey.APP_KILLED, startKnown = false),
        ).inOrder()
    }

    @Test
    fun writerOverflowsCloseTogetherBecomeOneGap() = runTest {
        val writer = Writer()
        val recorder = recorder(writer)

        recorder.onWriterOverflow(1_000L, 1_100L)
        recorder.onWriterOverflow(1_500L, 1_600L)
        recorder.onWriterOverflow(5_000L, 5_100L)
        recorder.flushOverflow(force = true)

        assertThat(writer.gaps).containsExactly(
            GapRecord(1_000L, 1_600L, GapCauseKey.WRITER_OVERFLOW),
            GapRecord(5_000L, 5_100L, GapCauseKey.WRITER_OVERFLOW),
        ).inOrder()
    }

    @Test
    fun anOpenOverflowWaitsUntilItIsQuiet() = runTest {
        val writer = Writer()
        val recorder = recorder(writer)
        recorder.onWriterOverflow(1_000L, 1_100L)

        recorder.flushOverflow(force = false)
        assertThat(writer.gaps).isEmpty()

        advanceTimeBy(1_001L)
        recorder.flushOverflow(force = false)
        assertThat(writer.gaps).hasSize(1)
    }

    @Test
    fun writeFailuresAreCounted() = runTest {
        val writer = Writer().apply { fail = true }
        val recorder = recorder(writer)

        recorder.onEvent(crash(ModemCrash.ModemState.MODEM_STATE_RUNNING, ModemCrash.ModemState.MODEM_STATE_CRASHED))
        recorder.report(RecorderGap(1L, 2L, 1L, 2L, MonitoringGap.Reason.REASON_APP_KILLED))

        assertThat(recorder.writeFailures).isEqualTo(2L)
    }
}
