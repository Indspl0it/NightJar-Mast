package dev.nightjar.mast.app.wiring.research

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.readers.TestTableChanges
import dev.nightjar.mast.ui.design.chart.core.MessageRateBin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.EncryptedLogMeta
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ModemRateAdaptersTest {

    private fun meta(direction: EncryptedLogMeta.Direction, count: Int = 0) =
        NormalizedEvent(encrypted_log_meta = EncryptedLogMeta(log_code = 0xB0C0, direction = direction, count = count))

    private val noHistory = RateHistory { _, _, bins -> List(bins) { MessageRateBin(null, null) } }

    @Test
    fun liveCountsEveryFrameInTheTotalOfTheSecondOfTheRecord() = runTest {
        val bus = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 16)
        var now = 100_000L
        val source = EncryptedLogRateSource(bus, { true }, noHistory, { now }, StandardTestDispatcher(testScheduler), TestTableChanges())

        source.live().test {
            val first = awaitItem()
            assertThat(first.bins).hasSize(EncryptedLogRateSource.LIVE_BINS)
            assertThat(first.bins.all { it.sent == null && it.received == null }).isTrue()
            assertThat(first.binSeconds).isEqualTo(1)
            assertThat(first.total).isTrue()
            bus.subscriptionCount.first { it > 0 }

            bus.emit(meta(EncryptedLogMeta.Direction.DIRECTION_UNSPECIFIED))
            assertThat(awaitItem().bins.last()).isEqualTo(MessageRateBin(sent = 1, received = 0))
            // One event with a count of 2 stands for two frames.
            bus.emit(meta(EncryptedLogMeta.Direction.DIRECTION_UNSPECIFIED, count = 2))
            bus.emit(NormalizedEvent())
            val same = expectMostRecentItem()
            assertThat(same.bins.last()).isEqualTo(MessageRateBin(sent = 3, received = 0))
            assertThat(same.bins[same.bins.size - 2]).isEqualTo(MessageRateBin(null, null))

            // Three seconds later: the quiet seconds are zero, the new record is in the last bin.
            now += 3_000L
            bus.emit(meta(EncryptedLogMeta.Direction.DIRECTION_UNSPECIFIED))
            val later = awaitItem()
            assertThat(later.bins.takeLast(4)).containsExactly(
                MessageRateBin(sent = 3, received = 0),
                MessageRateBin(sent = 0, received = 0),
                MessageRateBin(sent = 0, received = 0),
                MessageRateBin(sent = 1, received = 0),
            ).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theLiveChartMovesAtTheMinuteTickAndNotByATimer() = runTest {
        val bus = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 16)
        val ticks = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val source = EncryptedLogRateSource(
            bus, { true }, noHistory, { testScheduler.currentTime }, StandardTestDispatcher(testScheduler), TestTableChanges(),
            minuteTicks = ticks,
        )

        source.live().test {
            awaitItem()
            advanceTimeBy(3_600_000L)
            expectNoEvents()
            ticks.subscriptionCount.first { it > 0 }
            ticks.emit(Unit)
            assertThat(awaitItem().bins.last()).isEqualTo(MessageRateBin(sent = 0, received = 0))
            cancelAndIgnoreRemainingEvents()
        }
        advanceUntilIdle()
    }

    @Test
    fun aSecondWithoutTheBridgeIsUnknownNotZero() = runTest {
        val bus = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 16)
        val source = EncryptedLogRateSource(bus, { false }, noHistory, { 0L }, StandardTestDispatcher(testScheduler), TestTableChanges())

        source.live().test {
            awaitItem()
            bus.subscriptionCount.first { it > 0 }
            bus.emit(meta(EncryptedLogMeta.Direction.DIRECTION_UL))
            assertThat(awaitItem().bins.last()).isEqualTo(MessageRateBin(null, null))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theDayChartReadsAgainOnlyWhenTheGapsChangeAndNotOnATimer() = runTest {
        var reads = 0
        val history = RateHistory { _, _, bins ->
            reads++
            List(bins) { MessageRateBin(reads, 0) }
        }
        val tables = TestTableChanges()
        val source = EncryptedLogRateSource(MutableSharedFlow(), { true }, history, { 5_000L }, StandardTestDispatcher(testScheduler), tables)

        source.lastDay().test {
            assertThat(awaitItem().bins.first().sent).isEqualTo(1)
            advanceTimeBy(3_600_000L)
            expectNoEvents()

            // New stored events do not start a read: the records are added in memory.
            tables.changed("events")
            expectNoEvents()

            tables.changed("monitoring_gaps")
            assertThat(awaitItem().bins.first().sent).isEqualTo(2)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aRecordIsAddedToTheCurrentBinWithoutAReadAndANewPeriodMovesTheBins() = runTest {
        var reads = 0
        val history = RateHistory { _, _, bins ->
            reads++
            List(bins) { MessageRateBin(0, 0) }
        }
        val bus = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 16)
        var now = 10L * EncryptedLogRateSource.DAY_BIN_MS + 5_000L
        val source = EncryptedLogRateSource(bus, { true }, history, { now }, StandardTestDispatcher(testScheduler), TestTableChanges())

        source.lastDay().test {
            awaitItem()
            bus.subscriptionCount.first { it > 0 }

            bus.emit(meta(EncryptedLogMeta.Direction.DIRECTION_UL))
            bus.emit(meta(EncryptedLogMeta.Direction.DIRECTION_DL))
            testScheduler.runCurrent()
            val first = expectMostRecentItem()
            // The log header has no direction: every record counts into the one total series.
            assertThat(first.bins.last()).isEqualTo(MessageRateBin(sent = 2, received = 0))

            // The next 15-minute period: the old last bin moves left and the new last bin holds the record.
            now += EncryptedLogRateSource.DAY_BIN_MS
            bus.emit(meta(EncryptedLogMeta.Direction.DIRECTION_UL))
            val moved = awaitItem()
            assertThat(moved.bins).hasSize(EncryptedLogRateSource.DAY_BINS)
            assertThat(moved.bins[moved.bins.size - 2]).isEqualTo(MessageRateBin(sent = 2, received = 0))
            assertThat(moved.bins.last()).isEqualTo(MessageRateBin(sent = 1, received = 0))
            assertThat(reads).isEqualTo(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun anUnknownBinStaysUnknownWhenARecordArrives() = runTest {
        val bus = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 16)
        val source = EncryptedLogRateSource(bus, { true }, noHistory, { 5_000L }, StandardTestDispatcher(testScheduler), TestTableChanges())

        source.lastDay().test {
            awaitItem()
            bus.subscriptionCount.first { it > 0 }

            bus.emit(meta(EncryptedLogMeta.Direction.DIRECTION_UL))
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun lastDayAsksForNinetySixQuarterHourBinsEndingAfterNow() = runTest {
        var asked: Triple<Long, Long, Int>? = null
        val history = RateHistory { from, bin, bins ->
            asked = Triple(from, bin, bins)
            List(bins) { MessageRateBin(1, 1) }
        }
        val now = 10L * EncryptedLogRateSource.DAY_BIN_MS + 5_000L
        val source = EncryptedLogRateSource(MutableSharedFlow(), { true }, history, { now }, StandardTestDispatcher(testScheduler), TestTableChanges())

        val day = source.lastDay().first()

        val end = 11L * EncryptedLogRateSource.DAY_BIN_MS
        assertThat(asked).isEqualTo(
            Triple(end - EncryptedLogRateSource.DAY_BINS * EncryptedLogRateSource.DAY_BIN_MS, EncryptedLogRateSource.DAY_BIN_MS, 96),
        )
        assertThat(day.bins).hasSize(96)
        assertThat(day.binSeconds).isEqualTo(900)
    }

    @Test
    fun historyCountsAllFramesAndMarksGapsAndUnmonitoredBinsUnknown() = runTest {
        val ul = EncryptedLogMeta.ADAPTER.encode(EncryptedLogMeta(direction = EncryptedLogMeta.Direction.DIRECTION_UL))
        val dl = EncryptedLogMeta.ADAPTER.encode(EncryptedLogMeta(direction = EncryptedLogMeta.Direction.DIRECTION_DL))
        val rows = mapOf(
            100L to listOf(ul, dl, dl, byteArrayOf(0x7F)),
            200L to listOf(ul),
            300L to List(5) { ul },
        )
        val history = StoreRateHistory(
            metaPayloads = { from, _, _ -> rows[from].orEmpty() },
            firstStoredMs = { _, _ -> 150L },
            gaps = { _, _ -> listOf(250L..260L) },
            maxRowsPerBin = 4,
        )

        val bins = history.bins(fromMs = 0L, binMs = 100L, bins = 5)

        assertThat(bins).containsExactly(
            // Ends before the first stored event: not monitored.
            MessageRateBin(null, null),
            // The bad record is skipped.
            MessageRateBin(sent = 3, received = 0),
            // Overlaps a monitoring gap.
            MessageRateBin(null, null),
            // More records than the cap: the count would be cut.
            MessageRateBin(null, null),
            // Monitored and quiet.
            MessageRateBin(sent = 0, received = 0),
        ).inOrder()
    }

    @Test
    fun historyWithNoStoredEventIsAllUnknown() = runTest {
        val history = StoreRateHistory({ _, _, _ -> emptyList() }, { _, _ -> null }, { _, _ -> emptyList() })

        assertThat(history.bins(0L, 10L, 3)).containsExactly(
            MessageRateBin(null, null),
            MessageRateBin(null, null),
            MessageRateBin(null, null),
        )
    }
}
