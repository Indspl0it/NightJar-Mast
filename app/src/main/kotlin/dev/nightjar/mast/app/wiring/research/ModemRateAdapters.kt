package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.app.wiring.readers.ReadTables
import dev.nightjar.mast.research.home.ModemRateSource
import dev.nightjar.mast.store.radio.TableChanges
import dev.nightjar.mast.ui.design.chart.core.MessageRateBin
import dev.nightjar.mast.ui.design.chart.core.MessageRateData
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.EncryptedLogMeta
import nightjar.contract.v1.NormalizedEvent
import java.io.IOException

/**
 * The stored message counts of the modem for the 24-hour chart. [StoreRateHistory] is the app
 * implementation.
 */
fun interface RateHistory {
    /**
     * [bins] bins of [binMs] each, the first starting at [fromMs]. A bin that NightJar did not
     * monitor, or could not count, is a bin with null counts.
     */
    suspend fun bins(fromMs: Long, binMs: Long, bins: Int): List<MessageRateBin>
}

/**
 * [ModemRateSource] over the encrypted modem log records.
 *
 * The log header has no direction, so the chart shows one series: every counted frame is one
 * message in the total (the chart is in total mode).
 *
 * - [live]: counts the records on the event bus, one bin per second for the last 5 minutes. A
 *   second before the chart started, or a second in which [monitored] was false (no bridge
 *   connection), is a bin with null counts. The chart moves when a record arrives and at each
 *   system minute tick ([minuteTicks]) while a screen collects it. No 1 s timer runs.
 * - [lastDay]: reads [history] for the last 24 hours in 15-minute bins once when it is collected,
 *   and again when the monitoring gaps change (the store tells the app) and at each [refreshOn]
 *   event. Between reads it adds each record of the bus to the current 15-minute bin in memory, and
 *   moves the bins when a record falls in a new 15-minute period. No timer runs, and a burst of
 *   records causes no read. A record that the bus delivers while a read runs can count twice in
 *   its bin until the next read.
 *
 * @param events The events of the bus.
 * @param monitored True while the bridge connection is up.
 * @param changes The store change source for the day chart.
 */
class EncryptedLogRateSource(
    private val events: Flow<NormalizedEvent>,
    private val monitored: () -> Boolean,
    private val history: RateHistory,
    private val wallMs: () -> Long,
    private val io: CoroutineDispatcher,
    private val changes: TableChanges,
    private val refreshOn: Flow<Unit> = emptyFlow(),
    private val minuteTicks: Flow<Unit> = emptyFlow(),
) : ModemRateSource {
    override fun live(): Flow<MessageRateData> = channelFlow {
        // Each collector has its own bins. The last bin is the current second.
        val bins = ArrayDeque<MessageRateBin>(LIVE_BINS)
        repeat(LIVE_BINS) { bins.addLast(UNKNOWN) }
        var lastSecond = wallMs() / LIVE_BIN_MS
        val lock = Mutex()
        send(MessageRateData(bins.toList(), binSeconds = 1, total = true))

        // Moves the chart to the current second, adds the frames (if any) and sends the chart.
        suspend fun advance(frames: Int = 0) = lock.withLock {
            val second = maxOf(wallMs() / LIVE_BIN_MS, lastSecond)
            val known = monitored()
            // The seconds since the last step had no record: zero counts, or unknown when the
            // bridge connection is down.
            val idle = minOf(second - lastSecond, LIVE_BINS.toLong()).toInt()
            repeat(idle) {
                bins.removeFirst()
                bins.addLast(if (known) MessageRateBin(sent = 0, received = 0) else UNKNOWN)
            }
            lastSecond = second
            if (frames > 0) {
                val current = bins.removeLast()
                bins.addLast(if (known) MessageRateBin(sent = (current.sent ?: 0) + frames, received = 0) else UNKNOWN)
            }
            send(MessageRateData(bins.toList(), binSeconds = 1, total = true))
        }

        // Each record moves the chart. With no records, the system minute tick moves it while a
        // screen collects it; it ends with the collector, so nothing runs when the chart is off screen.
        launch { minuteTicks.collect { advance() } }
        events.collect { event ->
            val meta = event.encrypted_log_meta
            // One event can stand for many frames.
            if (meta != null) advance(maxOf(meta.count, 1))
        }
    }.conflate()

    override fun lastDay(): Flow<MessageRateData> = channelFlow {
        // Each collector has its own bins. They are replaced at each read and moved by the records.
        val lock = Mutex()
        var firstBinMs = 0L
        val bins = ArrayList<MessageRateBin>(DAY_BINS)

        fun snapshot() = MessageRateData(bins.toList(), binSeconds = (DAY_BIN_MS / MS_PER_SECOND).toInt(), total = true)

        suspend fun read() = lock.withLock {
            val end = (wallMs() / DAY_BIN_MS + 1) * DAY_BIN_MS
            val start = end - DAY_BINS * DAY_BIN_MS
            val stored = history.bins(start, DAY_BIN_MS, DAY_BINS)
            firstBinMs = start
            bins.clear()
            bins.addAll(stored)
            send(snapshot())
        }

        // Adds one record to its 15-minute bin. Before the first read there are no bins to add to.
        // The records carry no direction: every frame counts into the total (the sent series).
        suspend fun add(frames: Int) = lock.withLock {
            if (bins.size != DAY_BINS) return@withLock
            val known = monitored()
            var index = ((wallMs() - firstBinMs) / DAY_BIN_MS).toInt().coerceAtLeast(0)
            if (index >= DAY_BINS) {
                // The record is in a newer 15-minute period: move the bins, fill the new ones.
                val shift = minOf(index - DAY_BINS + 1, DAY_BINS)
                repeat(shift) {
                    bins.removeAt(0)
                    bins.add(if (known) MessageRateBin(sent = 0, received = 0) else UNKNOWN)
                }
                firstBinMs += (index - DAY_BINS + 1) * DAY_BIN_MS
                index = DAY_BINS - 1
            }
            val current = bins[index]
            val sent = current.sent
            bins[index] = if (!known || sent == null) current else MessageRateBin(sent = sent + frames, received = 0)
            send(snapshot())
        }

        launch { merge(changes.observe(ReadTables.RATE_DAY), refreshOn).conflate().collect { read() } }
        this@EncryptedLogRateSource.events.collect { event ->
            val meta = event.encrypted_log_meta
            // One event can stand for many frames.
            if (meta != null) add(maxOf(meta.count, 1))
        }
    }.conflate().distinctUntilChanged().flowOn(io)

    companion object {
        /** 5 minutes of 1-second bins. */
        const val LIVE_BINS: Int = 300
        const val LIVE_BIN_MS: Long = 1_000L

        /** 24 hours of 15-minute bins. */
        const val DAY_BINS: Int = 96
        const val DAY_BIN_MS: Long = 15L * 60_000L

        private const val MS_PER_SECOND: Long = 1_000L
        private val UNKNOWN = MessageRateBin(sent = null, received = null)
    }
}

/**
 * [RateHistory] over the stored encrypted modem log records and the monitoring gaps.
 *
 * A bin is unknown (null counts) when it overlaps a monitoring gap, when it ends before the first
 * stored record of the range, or when it holds more than [maxRowsPerBin] records (the count
 * would be cut). Records that do not decode are skipped.
 *
 * @param metaPayloads The body bytes of the encrypted log records with a time in
 *   `[fromMs, toMs)`, at most `limit`.
 * @param firstStoredMs The time of the first stored event of any type in `[fromMs, toMs)`, or null.
 * @param gaps The monitoring gaps that overlap `[fromMs, toMs)`. An open gap ends at `toMs`.
 */
class StoreRateHistory(
    private val metaPayloads: suspend (fromMs: Long, toMs: Long, limit: Int) -> List<ByteArray>,
    private val firstStoredMs: suspend (fromMs: Long, toMs: Long) -> Long?,
    private val gaps: suspend (fromMs: Long, toMs: Long) -> List<LongRange>,
    private val maxRowsPerBin: Int = MAX_ROWS_PER_BIN,
) : RateHistory {
    override suspend fun bins(fromMs: Long, binMs: Long, bins: Int): List<MessageRateBin> {
        require(binMs > 0 && bins >= 0) { "The bins need a positive width" }
        val toMs = fromMs + binMs * bins
        val first = firstStoredMs(fromMs, toMs)
        val gapList = gaps(fromMs, toMs)
        return (0 until bins).map { index ->
            val binStart = fromMs + binMs * index
            val binEnd = binStart + binMs
            val inGap = gapList.any { it.first < binEnd && it.last >= binStart }
            if (first == null || binEnd <= first || inGap) {
                UNKNOWN
            } else {
                count(binStart, binEnd)
            }
        }
    }

    private suspend fun count(fromMs: Long, toMs: Long): MessageRateBin {
        val rows = metaPayloads(fromMs, toMs, maxRowsPerBin + 1)
        if (rows.size > maxRowsPerBin) return UNKNOWN
        var total = 0
        for (bytes in rows) {
            val meta = decode(bytes) ?: continue
            total += maxOf(meta.count, 1)
        }
        return MessageRateBin(sent = total, received = 0)
    }

    private fun decode(bytes: ByteArray): EncryptedLogMeta? = try {
        EncryptedLogMeta.ADAPTER.decode(bytes)
    } catch (_: IOException) {
        null
    } catch (_: IllegalStateException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        /** More records than this in one 15-minute bin give an unknown bin. */
        const val MAX_ROWS_PER_BIN: Int = 50_000

        private val UNKNOWN = MessageRateBin(sent = null, received = null)
    }
}
