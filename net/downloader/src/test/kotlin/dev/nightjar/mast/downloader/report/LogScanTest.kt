package dev.nightjar.mast.downloader.report

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.fake.FakeDownloadLogDao
import kotlinx.coroutines.test.runTest
import org.junit.Test

class LogScanTest {

    private val dao = FakeDownloadLogDao()

    @Test
    fun anEmptyLogProvesNothingWasUploaded() = runTest {
        val scan = scanLog(dao, NOW_MS)

        assertThat(scan.totals).isEmpty()
        assertThat(scan.requests).isEqualTo(0)
        assertThat(scan.nothingUploaded).isTrue()
    }

    @Test
    fun totalsCountTheLast30DaysByPurpose() = runTest {
        dao.insert(logRow(daysAgo = 0.5, bytesIn = 100))
        dao.insert(logRow(daysAgo = 3.0, bytesIn = 200))
        dao.insert(logRow(daysAgo = 4.0, bytesIn = 0, blockedReason = "leak:cell_id"))
        dao.insert(logRow(daysAgo = 10.0, purpose = "unknown", bytesIn = 50))
        dao.insert(logRow(daysAgo = 31.0, bytesIn = 9_999))

        val scan = scanLog(dao, NOW_MS)

        assertThat(
            scan.totals["tiles"],
        ).isEqualTo(PurposeTotals(requests = 3, bytesIn = 300, bytesOut = 0, blocked = 1))
        assertThat(
            scan.totals["unknown"],
        ).isEqualTo(PurposeTotals(requests = 1, bytesIn = 50, bytesOut = 0, blocked = 0))
        assertThat(scan.requests).isEqualTo(5)
    }

    @Test
    fun aRowFromAClockChangeAfterNowCounts() = runTest {
        dao.insert(logRow(daysAgo = -2.0, bytesIn = 70))

        val scan = scanLog(dao, NOW_MS)

        assertThat(scan.totals["tiles"]?.requests).isEqualTo(1)
    }

    @Test
    fun bytesSentAnywhereInTheLogBreakTheProof() = runTest {
        dao.insert(logRow(daysAgo = 1.0))
        dao.insert(logRow(daysAgo = 500.0, bytesOut = 12))

        val scan = scanLog(dao, NOW_MS)

        assertThat(scan.bytesOut).isEqualTo(12)
        assertThat(scan.nothingUploaded).isFalse()
    }

    @Test
    fun aSentRequestOtherThanGetBreaksTheProof() = runTest {
        dao.insert(logRow(daysAgo = 60.0, method = "POST"))

        assertThat(scanLog(dao, NOW_MS).nothingUploaded).isFalse()
    }

    @Test
    fun aBlockedRequestOtherThanGetWasNeverSent() = runTest {
        dao.insert(logRow(daysAgo = 1.0, method = "POST", blockedReason = "method"))

        val scan = scanLog(dao, NOW_MS)

        assertThat(scan.sentNonGet).isEqualTo(0)
        assertThat(scan.nothingUploaded).isTrue()
    }

    @Test
    fun theWindowsCoverAllTimeWithNoGapAndNoOverlap() {
        listOf(NOW_MS, 0L, Long.MIN_VALUE + 1_000, Long.MAX_VALUE - 1_000).forEach { now ->
            val windows = scanWindows(now)

            assertThat(windows.first().second).isEqualTo(Long.MAX_VALUE)
            assertThat(windows.last().first).isEqualTo(Long.MIN_VALUE)
            windows.forEach { (from, to) -> assertThat(from).isLessThan(to) }
            windows.zipWithNext().forEach { (newer, older) -> assertThat(older.second).isEqualTo(newer.first) }
        }
    }

    @Test
    fun saturatingArithmeticHoldsAtTheLimits() {
        assertThat(saturatingAdd(Long.MAX_VALUE, 1)).isEqualTo(Long.MAX_VALUE)
        assertThat(saturatingAdd(Long.MIN_VALUE, -1)).isEqualTo(Long.MIN_VALUE)
        assertThat(saturatingSub(Long.MIN_VALUE, 1)).isEqualTo(Long.MIN_VALUE)
        assertThat(saturatingSub(0, Long.MIN_VALUE)).isEqualTo(Long.MAX_VALUE)
        assertThat(saturatingSub(10, 3)).isEqualTo(7)
    }

    @Test
    fun totalsStopCountingAtTheIntLimit() {
        val full = PurposeTotals(requests = Int.MAX_VALUE, bytesIn = Long.MAX_VALUE, bytesOut = 0, blocked = 0)

        assertThat(full.plus(logRow(blockedReason = "x"))).isEqualTo(full)
        assertThat(PurposeTotals.EMPTY.plus(logRow(bytesIn = -5)).bytesIn).isEqualTo(0)
    }
}
