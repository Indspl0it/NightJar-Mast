package dev.nightjar.mast.ui.health.state.bootgap

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.entity.RawEventRef
import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.store.EventQuery
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.ui.health.vm.BlindCause
import dev.nightjar.mast.ui.health.vm.CoverageKind
import dev.nightjar.mast.ui.health.vm.CoverageSpanUi
import dev.nightjar.mast.ui.health.vm.coverageDays
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class BootGapTest {
    private val milli = 1_000_000L

    /** A gap event sent when monitoring starts: wall time [wallMs] at monotonic time [elapsedMs]. */
    private fun gap(wallMs: Long, elapsedMs: Long, startMs: Long, endMs: Long, reason: MonitoringGap.Reason) =
        NormalizedEvent(
            sim = -1,
            ts_wall_ms = wallMs,
            ts_elapsed_ns = elapsedMs * milli,
            monitoring_gap = MonitoringGap(
                start_elapsed_ns = startMs * milli,
                end_elapsed_ns = endMs * milli,
                reason = reason,
            ),
        )

    @Test
    fun `boot gap converts monotonic ends to wall time`() {
        // Power-on at monotonic 0, monitoring starts at 90 s; the event is sent at monotonic 100 s.
        val events = listOf(gap(1_000_100_000, 100_000, 0, 90_000, MonitoringGap.Reason.REASON_BOOT_GAP))
        assertThat(bootGaps(events)).containsExactly(TimeSpan(1_000_000_000, 1_000_090_000))
    }

    @Test
    fun `other gap reasons and bad times are dropped, overlaps merge`() {
        val events = listOf(
            gap(2_000_000, 100, 0, 50, MonitoringGap.Reason.REASON_BRIDGE_DOWN),
            gap(2_000_000, 100, 60, 10, MonitoringGap.Reason.REASON_BOOT_GAP),
            gap(0, 100, 0, 50, MonitoringGap.Reason.REASON_BOOT_GAP),
            gap(5_000_100, 100, 0, 40, MonitoringGap.Reason.REASON_BOOT_GAP),
            gap(5_000_120, 120, 30, 70, MonitoringGap.Reason.REASON_BOOT_GAP),
        )
        assertThat(bootGaps(events)).containsExactly(TimeSpan(5_000_000, 5_000_070))
    }

    @Test
    fun `boot gap shows as a labelled blind spot even when the feed does not list it`() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 11, 20)
        val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val now = start + 10 * 60 * 60 * 1000
        val boot = TimeSpan(start + 60 * 60 * 1000, start + 61 * 60 * 1000)
        val cover = Coverage(day, day, seenMs = now - start, blindSpans = emptyList(), measuredFromMs = start, measuredToMs = now)
        val spans = coverageDays(cover, emptyList(), zone, now, listOf(boot)).single().spans
        assertThat(spans).contains(CoverageSpanUi(boot.startMs, boot.endMs, CoverageKind.BLIND, BlindCause.BOOT_GAP))
    }

    private class Store(private val events: List<NormalizedEvent>?) : EventStore {
        var last: EventQuery? = null

        override suspend fun appendBatch(events: List<NormalizedEvent>) = error("Health never writes events.")

        override suspend fun bySeqRange(fromSeq: Long, toSeq: Long, limit: Int): List<NormalizedEvent> = emptyList()

        override suspend fun query(query: EventQuery): List<NormalizedEvent> {
            last = query
            return events ?: throw IllegalStateException("broken")
        }

        override suspend fun maxSeq(): Long? = null

        override suspend fun resolveRaw(ref: RawEventRef): ByteArray? = null

        override suspend fun purgeBefore(cutoffWallMs: Long): Int = error("Health never writes events.")
    }

    @Test
    fun `reader asks for gap events and a store error gives no gap`() = runTest {
        val clock = Clock.fixed(Instant.ofEpochMilli(10L * 24 * 60 * 60 * 1000), ZoneOffset.UTC)
        val store = Store(listOf(gap(5_000_100, 100, 0, 40, MonitoringGap.Reason.REASON_BOOT_GAP)))
        assertThat(BootGapReader(store, clock).gaps.first()).hasSize(1)
        assertThat(store.last?.types).containsExactly(EventType.MONITORING_GAP)
        assertThat(BootGapReader(Store(null), clock).gaps.first()).isEmpty()
        assertThat(BootGapReader(null, clock).gaps.first()).isEmpty()
    }
}
