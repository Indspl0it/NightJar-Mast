package dev.nightjar.mast.recorder.health

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.runtime.MonitoringGapSink
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import dev.nightjar.mast.recorder.runtime.RecorderGap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Records the health of the modem link: message rates, modem restarts and monitoring gaps.
 *
 * - Rates: after each [FLUSH_EVERY_COUNT] counted messages, when a message comes in a new minute
 *   (by the time of the message), and at the stop, one `modem_rates` row per message class that
 *   had messages. A row never covers more than one minute. The row time is the time of the first
 *   counted message. The recorder runs no timer.
 * - Rate classes: each encrypted-log code (`meta_0x<code>`, at most [MAX_META_CLASSES],
 *   the rest in `meta_other`) with count and bytes, and the decoder counters (`f3_total`,
 *   `f3_unmatched`, `f3_stripped`, `meta_total`).
 * - Restarts: a `modem_restarts` row at once for each modem crash, stop, or start after a stop,
 *   with the serving cell key at that time.
 * - Gaps: a `monitoring_gaps` row for each gap marker on the bus (bridge disconnect, lost log
 *   mask, ring overflow, modem restart), for each gap that the recorder controller finds at start
 *   (app process death, reboot), and for each writer overflow. Overflows that follow each other
 *   within [OVERFLOW_MERGE_MS] become one row.
 *
 * All rows stay on the phone.
 */
@Singleton
class ModemHealthRecorder @Inject constructor(
    private val bus: EventBus,
    private val writer: ModemHealthWriter,
    private val clock: Clock,
) : RecorderComponent, MonitoringGapSink {
    override val name: String = "modem_health_recorder"

    private val lock = Any()
    private val rates = RateWindow()
    private var lastServingKey: String? = null
    private var restartOpen = false
    private var overflow: LongRange? = null
    private var overflowLastSeenMs = 0L

    // Closed overflow gaps that wait for the next flush. Bounded: the oldest are merged.
    private val pendingOverflows = ArrayDeque<LongRange>()
    private val failureCount = AtomicLong(0L)

    // Counted messages since the last rate flush, and the wall time of the first one. Guarded by lock.
    private var countedSinceFlush = 0
    private var windowStartMs = 0L

    /** Rows that could not be written. */
    val writeFailures: Long get() = failureCount.get()

    /**
     * Follows the bus until it is cancelled. There is no timer: the rates go out after each
     * [FLUSH_EVERY_COUNT] counted messages, and at the stop, also when the stop cancels this call.
     */
    override suspend fun run() {
        try {
            bus.events(EventFilter.ALL).collect { onEvent(it) }
        } finally {
            withContext(NonCancellable) { flush() }
        }
    }

    /**
     * Writes the counted rates and every overflow gap now. The recorder calls it at the stop. The
     * app calls it when it goes to the background.
     */
    suspend fun flush() {
        flushRates()
        flushOverflow(force = true)
    }

    /** Called with the lock held. Counts one message of a rate class that came at [wallMs]. */
    private fun counted(wallMs: Long) {
        if (countedSinceFlush == 0) windowStartMs = wallMs
        countedSinceFlush++
    }

    /**
     * Writes the rates counted so far when a message that comes at [wallMs] is in a later or an
     * earlier minute than the first counted message. The row of the old minute is then closed, so a
     * row never covers a period edge, also at a low message rate.
     */
    private suspend fun closeRowAtPeriodEdge(wallMs: Long) {
        val edge = synchronized(lock) {
            countedSinceFlush > 0 && wallMs / MINUTE_MS != windowStartMs / MINUTE_MS
        }
        if (edge) flushRates()
    }

    private fun flushDue(): Boolean = synchronized(lock) { countedSinceFlush >= FLUSH_EVERY_COUNT }

    /** Records a gap that the recorder controller found at start. */
    override suspend fun report(gap: RecorderGap) {
        val cause = when (gap.reason) {
            MonitoringGap.Reason.REASON_BOOT_GAP -> GapCauseKey.REBOOT
            else -> GapCauseKey.APP_KILLED
        }
        val start = gap.startWallMs
        val record = if (start == null) {
            GapRecord(startMs = gap.endWallMs, endMs = gap.endWallMs, cause = cause, startKnown = false)
        } else {
            GapRecord(startMs = minOf(start, gap.endWallMs), endMs = gap.endWallMs, cause = cause)
        }
        write { writer.writeGap(record) }
    }

    /**
     * Reports rows that the store writer dropped between [fromMs] and [toMs]. The app calls it for
     * each drop that the batching writer reports. Never suspends.
     */
    fun onWriterOverflow(fromMs: Long, toMs: Long) {
        val range = minOf(fromMs, toMs).coerceAtLeast(0L)..maxOf(fromMs, toMs).coerceAtLeast(0L)
        synchronized(lock) {
            val open = overflow
            overflow = if (open != null && range.first <= open.last + OVERFLOW_MERGE_MS) {
                minOf(open.first, range.first)..maxOf(open.last, range.last)
            } else {
                // A new overflow far from the open one: the open one is closed at the next flush.
                if (open != null) addPending(open)
                range
            }
            overflowLastSeenMs = clock.wallMs()
        }
    }

    /** Called with the lock held. Keeps at most [MAX_PENDING_OVERFLOWS] gaps by merging the two oldest. */
    private fun addPending(range: LongRange) {
        pendingOverflows.addLast(range)
        while (pendingOverflows.size > MAX_PENDING_OVERFLOWS) {
            val first = pendingOverflows.removeFirst()
            val second = pendingOverflows.removeFirst()
            pendingOverflows.addFirst(minOf(first.first, second.first)..maxOf(first.last, second.last))
        }
    }

    /** Writes the overflow gaps that are closed: older than [OVERFLOW_MERGE_MS], or all when [force]. */
    internal suspend fun flushOverflow(force: Boolean) {
        val toWrite = synchronized(lock) {
            val out = ArrayList<LongRange>(pendingOverflows)
            pendingOverflows.clear()
            val open = overflow
            if (open != null && (force || clock.wallMs() - overflowLastSeenMs > OVERFLOW_MERGE_MS)) {
                out += open
                overflow = null
            }
            out
        }
        for (range in toWrite) {
            write { writer.writeGap(GapRecord(range.first, range.last, GapCauseKey.WRITER_OVERFLOW)) }
        }
    }

    internal suspend fun onEvent(event: NormalizedEvent) {
        event.cell_observed?.let { cell ->
            if (cell.serving && event.sim >= 0) {
                cell.cell?.let(CellKeys::fromProto)?.let { synchronized(lock) { lastServingKey = it } }
            }
            return
        }
        event.encrypted_log_meta?.let { meta ->
            // One event can stand for many frames of the same length.
            val frames = maxOf(meta.count, 1).toLong() and UINT32_MASK
            val bytes = (meta.length.toLong() and UINT32_MASK) * frames
            val wall = wallOf(event)
            closeRowAtPeriodEdge(wall)
            synchronized(lock) {
                counted(wall)
                rates.addMeta(meta.log_code, bytes, frames)
            }
            flushIfDue()
            return
        }
        event.decoder_stats?.let { stats ->
            val wall = wallOf(event)
            closeRowAtPeriodEdge(wall)
            synchronized(lock) {
                counted(wall)
                rates.addDecoder(stats)
            }
            flushIfDue()
            return
        }
        event.modem_crash?.let { crash ->
            restartOf(event, crash)?.let { restart -> write { writer.writeRestart(restart) } }
            return
        }
        event.monitoring_gap?.let { gap -> write { writer.writeGap(gapOf(event, gap)) } }
    }

    private fun restartOf(event: NormalizedEvent, crash: ModemCrash): ModemRestart? {
        val reasonState = synchronized(lock) {
            when (crash.to_state) {
                ModemCrash.ModemState.MODEM_STATE_CRASHED, ModemCrash.ModemState.MODEM_STATE_OFFLINE -> {
                    restartOpen = true
                    crash.to_state
                }
                ModemCrash.ModemState.MODEM_STATE_RUNNING -> {
                    // A start after a stop that the recorder did not see is still a restart.
                    val missed = !restartOpen && crash.from_state != ModemCrash.ModemState.MODEM_STATE_RUNNING
                    restartOpen = false
                    // A made-up restart that carries a number of restarts without an event always
                    // gets a row, so that the number is shown.
                    if (missed || crash.unseen_restarts > 0) crash.to_state else null
                }
                else -> null
            }
        } ?: return null
        val state = when (reasonState) {
            ModemCrash.ModemState.MODEM_STATE_CRASHED -> "crashed"
            ModemCrash.ModemState.MODEM_STATE_OFFLINE -> "offline"
            else -> "restarted"
        }
        val subsystem = crash.subsystem
            .filter { it.isLetterOrDigit() || it == '_' }
            .take(MAX_SUBSYSTEM)
            .ifEmpty { "modem" }
        val dump = if (crash.devcoredump) ", crash dump" else ""
        val unseen = if (crash.unseen_restarts > 0) {
            ", ${crash.unseen_restarts} earlier restarts while NightJar was not running"
        } else {
            ""
        }
        return ModemRestart(
            tsMs = wallOf(event),
            reason = "$subsystem $state$dump$unseen",
            cellKey = crash.last_cell?.let(CellKeys::fromProto) ?: synchronized(lock) { lastServingKey },
            crashMarkerRef = crash.crash_marker_seq.takeIf { it > 0 },
        )
    }

    private fun gapOf(event: NormalizedEvent, gap: MonitoringGap): GapRecord {
        val wall = wallOf(event)
        val at = event.ts_elapsed_ns
        fun toWall(elapsedNs: Long): Long =
            if (elapsedNs <= 0L) wall else (wall - (at - elapsedNs) / NS_PER_MS).coerceIn(0L, wall)
        val start = toWall(gap.start_elapsed_ns)
        val end = maxOf(start, toWall(gap.end_elapsed_ns))
        val cause = when (gap.reason) {
            MonitoringGap.Reason.REASON_BOOT_GAP -> GapCauseKey.REBOOT
            MonitoringGap.Reason.REASON_APP_KILLED -> GapCauseKey.APP_KILLED
            // Ring overflow, modem restart and unknown reasons: the bridge could not deliver data.
            else -> GapCauseKey.BRIDGE_DOWN
        }
        return GapRecord(start, end, cause)
    }

    private suspend fun flushIfDue() {
        if (!flushDue()) return
        flushRates()
        flushOverflow(force = false)
    }

    /** Writes the rates counted since the last flush, one row per class. Internal for tests. */
    internal suspend fun flushRates() {
        val rows = synchronized(lock) {
            val start = windowStartMs
            countedSinceFlush = 0
            rates.drain(start)
        }
        if (rows.isNotEmpty()) write { writer.writeRates(rows) }
    }

    private fun wallOf(event: NormalizedEvent): Long =
        if (event.ts_wall_ms > 0) event.ts_wall_ms else clock.wallMs().coerceAtLeast(0L)

    private suspend fun write(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            failureCount.incrementAndGet()
        }
    }

    companion object {
        /** The rates go out after this many counted messages. */
        const val FLUSH_EVERY_COUNT: Int = 500

        private const val MINUTE_MS: Long = 60_000L

        /** Writer overflows closer than this become one gap. */
        const val OVERFLOW_MERGE_MS: Long = 1_000L

        /** The most encrypted-log classes per interval. The rest count as `meta_other`. */
        const val MAX_META_CLASSES: Int = 32

        private const val MAX_SUBSYSTEM = 32
        private const val MAX_PENDING_OVERFLOWS = 64
        private const val NS_PER_MS: Long = 1_000_000L
        private const val UINT32_MASK: Long = 0xFFFF_FFFFL
    }
}
