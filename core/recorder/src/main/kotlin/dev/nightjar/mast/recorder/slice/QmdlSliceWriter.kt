package dev.nightjar.mast.recorder.slice

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.QmdlWindowRequest
import okio.ByteString
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Optional
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The counters of the slice writer.
 *
 * @property started slices with a row.
 * @property completed slices that ended complete, a shortened one included.
 * @property shortened complete slices that end before their window end: a cap, a bridge refusal,
 *   a stream that broke after its first bytes, too many failed requests, or monitoring off.
 * @property failed slices that ended with no bytes or with a file error. Their file is deleted.
 * @property recovered slices that a killed process left in the writing state, set to failed.
 * @property skippedNoDiag incidents without a slice because the raw modem log is not available.
 * @property skippedEarlierBoot incidents without a slice because their times are from an earlier
 *   boot.
 * @property bridgeFailures bridge requests that failed.
 * @property storeFailures store calls that failed.
 * @property fileFailures slice files that could not be created, written or closed.
 */
data class SliceStats(
    val started: Long,
    val completed: Long,
    val shortened: Long,
    val failed: Long,
    val recovered: Long,
    val skippedNoDiag: Long,
    val skippedEarlierBoot: Long,
    val bridgeFailures: Long,
    val storeFailures: Long,
    val fileFailures: Long = 0L,
)

/** Why [QmdlSliceWriter.startOnDemand] returns false now. */
enum class OnDemandBlock {
    /** The writer does not run: the recorder is off, or it has not started yet. */
    NOT_RUNNING,

    /** The raw modem log is not available. */
    RAW_LOG_UNAVAILABLE,

    /** The writer has no bridge, file or store port. */
    NO_PORTS,

    /** Another on-demand slice runs. */
    BUSY,
}

/**
 * Writes the raw modem log (QMDL: HDLC-framed DIAG packets) around incidents and on demand into
 * encrypted slice files, and lists each one in raw_slices.
 *
 * - An open incident of verdict "suspicious" or higher gets one slice from 5 minutes before its
 *   first activity to 5 minutes after its last activity. Only when the raw modem log is
 *   available (the Qualcomm tiers).
 * - The part before now is written at once. The writer then appends the new part after each
 *   [appendEveryFrames] raw modem log records that the app receives ([RawFrameSignal]), until 5
 *   minutes after the last activity. An update of the incident moves that end forward. No timer
 *   runs: the slice closes at the first record (or end of the time window) that the clock shows to
 *   be at or after the end, or when monitoring stops. A failed request ends the slice as shortened
 *   (as failed when it holds no byte). It is not asked again.
 * - An on-demand slice ([startOnDemand]) starts up to 30 minutes in the past, as far as the ring
 *   holds, and ends at [stopOnDemand] or after 60 minutes. It belongs to no incident.
 * - The SHA-256 and the size are of the plaintext. The row lists them when the slice is complete.
 * - Slices that belong to no incident share a cap of [UNPINNED_CAP_BYTES]. One slice holds at
 *   most [MAX_SLICE_BYTES]. A slice that reaches a cap is complete, but shorter.
 * - A slice file that a process kill left open cannot be finished (the last encrypted segment is
 *   missing). At the next start, the writer sets its row to failed and deletes the file.
 * - When monitoring goes off, an open slice is finished with what it holds.
 * - After a restart, an open incident that already has a complete slice gets no second one.
 *
 * Process kill: the rows of finished slices and their files survive. A slice in progress is lost
 * and set to failed at the next start. The writer only reads the bridge ring. It never writes to
 * the modem.
 */
@Singleton
class QmdlSliceWriter(
    private val incidents: IncidentStore,
    private val capabilities: CapabilityRegistry,
    private val clock: Clock,
    private val bridge: QmdlBridge?,
    private val files: SliceFiles?,
    private val store: SliceStore?,
    private val rawFrames: RawFrameSignal? = null,
    private val appendEveryFrames: Long = APPEND_EVERY_FRAMES,
) : RecorderComponent {

    @Inject
    constructor(
        incidents: IncidentStore,
        capabilities: CapabilityRegistry,
        clock: Clock,
        bridge: Optional<QmdlBridge>,
        files: Optional<SliceFiles>,
        store: Optional<SliceStore>,
        rawFrames: Optional<RawFrameSignal>,
    ) : this(
        incidents,
        capabilities,
        clock,
        bridge.orElse(null),
        files.orElse(null),
        store.orElse(null),
        rawFrames.orElse(null),
    )

    init {
        require(appendEveryFrames > 0) { "The append count must be positive: $appendEveryFrames" }
    }

    override val name: String = "qmdl_slice_writer"

    /** One slice in progress. [end] is the inclusive window end on the elapsed clock. */
    private class Job(
        val incidentId: Long?,
        val reason: String,
        val fromNs: Long,
        val fromMs: Long,
        endNs: Long,
        val unpinned: Boolean,
    ) {
        val end = MutableStateFlow(endNs)
    }

    /** What one bridge request gave. */
    private enum class Fetch { DONE, STOP }

    /** What went wrong in one answer stream. */
    private enum class Fault { EMPTY, TRANSIENT, PERMANENT, PROTOCOL }

    private class StreamFault(val fault: Fault) : Exception()

    private class SinkFailure(cause: IOException) : Exception(cause)

    private class Progress {
        var size = 0L
        var committed = 0L
        var lastNs = -1L
        var shortened = false
    }

    private val lock = Any()
    private val jobs = HashMap<Long, Job>()
    private val sliced = LinkedHashSet<Long>()
    private var onDemandJob: Job? = null
    private val onDemand = MutableStateFlow(false)

    /** The raw modem log records received since the writer started. Each one is an event for the slices. */
    private val frameCount = MutableStateFlow(0L)

    @Volatile
    private var scope: CoroutineScope? = null

    private val requestIds = AtomicLong(0L)
    private val fileSeq = AtomicLong(0L)
    private val started = AtomicLong(0L)
    private val completed = AtomicLong(0L)
    private val shortened = AtomicLong(0L)
    private val failed = AtomicLong(0L)
    private val recovered = AtomicLong(0L)
    private val skippedNoDiag = AtomicLong(0L)
    private val skippedEarlierBoot = AtomicLong(0L)
    private val bridgeFailures = AtomicLong(0L)
    private val storeFailures = AtomicLong(0L)
    private val fileFailures = AtomicLong(0L)

    /** True while an on-demand slice is written. */
    val onDemandRunning: StateFlow<Boolean> = onDemand.asStateFlow()

    /** The counters so far. */
    fun stats(): SliceStats = SliceStats(
        started = started.get(),
        completed = completed.get(),
        shortened = shortened.get(),
        failed = failed.get(),
        recovered = recovered.get(),
        skippedNoDiag = skippedNoDiag.get(),
        skippedEarlierBoot = skippedEarlierBoot.get(),
        bridgeFailures = bridgeFailures.get(),
        storeFailures = storeFailures.get(),
        fileFailures = fileFailures.get(),
    )

    override suspend fun run() {
        // Without the bridge, the files or the store there is nothing to write; the component is done.
        if (bridge == null || files == null || store == null) return
        recover(files, store)
        coroutineScope {
            scope = this
            rawFrames?.let { signal -> launch { signal.frames().collect { frameCount.update { it + 1L } } } }
            try {
                incidents.observeOpen().collect { onOpen(it) }
            } finally {
                scope = null
            }
        }
    }

    /** Starts or extends the slices of [open]. Does nothing while the writer does not run. */
    fun onOpen(open: List<Incident>) {
        val runScope = scope ?: return
        synchronized(lock) {
            for (incident in open) startOrExtendLocked(runScope, incident)
        }
    }

    /**
     * Starts an on-demand slice from [lookBackMs] in the past (at most 30 minutes, as far as the
     * ring holds) until [stopOnDemand] or [maxDurationMs] (at most 60 minutes). Values outside
     * the limits are moved to the nearest limit. Returns false when the writer does not run, the
     * raw modem log is not available, or an on-demand slice is already running. The caller
     * checks that research mode is on.
     */
    fun startOnDemand(lookBackMs: Long = MAX_LOOK_BACK_MS, maxDurationMs: Long = MAX_ON_DEMAND_MS): Boolean {
        val runScope = scope ?: return false
        if (!diagAvailable()) return false
        val job = synchronized(lock) {
            if (onDemandJob != null) return false
            val nowNs = clock.elapsedNs()
            val nowMs = clock.wallMs()
            val back = lookBackMs.coerceIn(0L, MAX_LOOK_BACK_MS)
            val duration = maxDurationMs.coerceIn(1L, MAX_ON_DEMAND_MS)
            val fromNs = (nowNs - back * NS_PER_MS).coerceAtLeast(0L)
            val fromMs = (nowMs - (nowNs - fromNs) / NS_PER_MS).coerceAtLeast(0L)
            Job(null, SliceKeys.REASON_ON_DEMAND, fromNs, fromMs, saturatingAdd(nowNs, duration * NS_PER_MS), unpinned = true)
                .also {
                    onDemandJob = it
                    onDemand.value = true
                }
        }
        runScope.launch {
            try {
                write(job)
            } finally {
                synchronized(lock) {
                    if (onDemandJob === job) {
                        onDemandJob = null
                        onDemand.value = false
                    }
                }
            }
        }
        return true
    }

    /**
     * Why [startOnDemand] would return false now, in words for the log, or null when it can start.
     * It reads state only and starts nothing.
     */
    fun onDemandBlockedReason(): String? = when (onDemandBlock()) {
        OnDemandBlock.NOT_RUNNING -> "the slice writer is not running"
        OnDemandBlock.RAW_LOG_UNAVAILABLE ->
            "the raw modem log is not available (${capabilities.availabilityOf(DIAG_RAW)?.status?.name ?: "unknown"})"
        OnDemandBlock.NO_PORTS -> "the slice writer has no bridge, file or store port"
        OnDemandBlock.BUSY -> "another on-demand slice runs"
        null -> null
    }

    /** The same as [onDemandBlockedReason], as a value: what stops [startOnDemand] now, or null when it can start. */
    fun onDemandBlock(): OnDemandBlock? {
        if (scope == null) return OnDemandBlock.NOT_RUNNING
        if (!diagAvailable()) return OnDemandBlock.RAW_LOG_UNAVAILABLE
        if (bridge == null || files == null || store == null) return OnDemandBlock.NO_PORTS
        return synchronized(lock) { if (onDemandJob != null) OnDemandBlock.BUSY else null }
    }

    /** Ends the on-demand slice now. Returns false when none is running. */
    fun stopOnDemand(): Boolean = synchronized(lock) {
        val job = onDemandJob ?: return false
        job.end.value = minOf(job.end.value, clock.elapsedNs())
        true
    }

    private fun startOrExtendLocked(runScope: CoroutineScope, incident: Incident) {
        if (incident.verdict.code < Verdict.WORTH_A_LOOK.code) return
        val id = incident.id.value
        val endNs = saturatingAdd(incident.endNs, MARGIN_NS)
        val running = jobs[id]
        if (running != null) {
            if (endNs > running.end.value) running.end.value = endNs
            return
        }
        if (id in sliced) return
        if (!diagAvailable()) {
            skippedNoDiag.incrementAndGet()
            return
        }
        // The elapsed clock starts again at each boot. A last activity after now is from an earlier boot.
        if (incident.endNs > clock.elapsedNs()) {
            skippedEarlierBoot.incrementAndGet()
            return
        }
        val job = Job(
            incidentId = id,
            reason = SliceKeys.REASON_INCIDENT,
            fromNs = (incident.startNs - MARGIN_NS).coerceAtLeast(0L),
            fromMs = (incident.startEpochMs - MARGIN_MS).coerceAtLeast(0L),
            endNs = endNs,
            unpinned = false,
        )
        jobs[id] = job
        if (sliced.size >= MAX_REMEMBERED) sliced.remove(sliced.first())
        sliced += id
        runScope.launch {
            try {
                write(job)
            } finally {
                synchronized(lock) { jobs.remove(id) }
            }
        }
    }

    private fun diagAvailable(): Boolean {
        val status = capabilities.availabilityOf(DIAG_RAW)?.status ?: return false
        return status == AvailabilityStatus.AVAILABLE || status == AvailabilityStatus.DEGRADED
    }

    private suspend fun recover(files: SliceFiles, store: SliceStore) {
        val stale = guarded(storeFailures) { store.writing() } ?: return
        for (row in stale) {
            guarded(storeFailures) { files.delete(row.fileName) }
            if (guarded(storeFailures) { store.update(row.copy(state = SliceKeys.STATE_FAILED, sizeBytes = 0L, sha256 = "")) } != null) {
                recovered.incrementAndGet()
            }
        }
    }

    private suspend fun write(job: Job) {
        val frames = bridge ?: return
        val disk = files ?: return
        val rows = store ?: return
        // After a restart, an incident that already has its slice gets no second one. A failed
        // lookup is not proof of a slice, so the slice is written.
        val incidentId = job.incidentId
        if (incidentId != null && guarded(storeFailures) { rows.hasCompleteSlice(incidentId) } == true) return
        val createdMs = clock.wallMs()
        val fileName = "${createdMs}_${job.incidentId ?: SliceKeys.REASON_ON_DEMAND}_${fileSeq.incrementAndGet()}.qmdl"
        val first = SliceRow(
            fromMs = job.fromMs,
            toMs = job.fromMs,
            fileName = fileName,
            sizeBytes = 0L,
            sha256 = "",
            incidentId = job.incidentId,
            reason = job.reason,
            state = SliceKeys.STATE_WRITING,
            createdMs = createdMs,
        )
        val id = guarded(storeFailures) { rows.insert(first) } ?: run {
            failed.incrementAndGet()
            return
        }
        started.incrementAndGet()
        val row = first.copy(id = id)
        val out = try {
            disk.create(fileName)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            fileFailures.incrementAndGet()
            finishFailed(disk, rows, row)
            return
        }
        val digest = MessageDigest.getInstance(SHA_256)
        val progress = Progress()
        var fileOk = true
        try {
            pump(job, frames, rows, row, progress) { bytes ->
                try {
                    out.write(bytes.toByteArray())
                } catch (e: IOException) {
                    throw SinkFailure(e)
                }
                digest.update(bytes.toByteArray())
                progress.size += bytes.size
            }
        } catch (e: SinkFailure) {
            fileOk = false
            fileFailures.incrementAndGet()
        } finally {
            withContext(NonCancellable) {
                val closed = closeQuietly(out)
                if (fileOk && !closed) fileFailures.incrementAndGet()
                if (fileOk && closed && progress.size > 0) {
                    finishComplete(rows, row, progress, hex(digest.digest()), job)
                } else {
                    finishFailed(disk, rows, row)
                }
            }
        }
    }

    /** Fetches the window of [job] part by part until its end, a cap or a stop. */
    private suspend fun pump(job: Job, frames: QmdlBridge, rows: SliceStore, row: SliceRow, progress: Progress, sink: (ByteString) -> Unit) {
        var nextFrom = job.fromNs
        while (true) {
            val target = minOf(clock.elapsedNs(), job.end.value)
            if (target >= nextFrom) {
                val budget = budget(job, rows, progress)
                if (budget <= 0L) {
                    progress.shortened = true
                    return
                }
                when (fetch(frames, nextFrom, target, budget, sink)) {
                    Fetch.DONE -> {
                        progress.lastNs = target
                        nextFrom = saturatingAdd(target, 1L)
                        val update = row.copy(sizeBytes = progress.size, toMs = wallAt(target))
                        if (guarded(storeFailures) { rows.update(update) } == true) progress.committed = progress.size
                    }
                    Fetch.STOP -> {
                        progress.shortened = true
                        return
                    }
                }
            }
            val end = job.end.value
            if (nextFrom > end) return
            val framesNow = frameCount.value
            // Wait for an event: enough new records for the next append, an end that moves earlier,
            // or a record that the clock shows to be at or after the end. No timer runs.
            combine(frameCount, job.end) { count, windowEnd -> count to windowEnd }
                .first { (count, windowEnd) ->
                    count - framesNow >= appendEveryFrames || windowEnd < end || clock.elapsedNs() >= windowEnd
                }
        }
    }

    /** The bytes that the slice may still take, or 0 when a cap is reached or not known. */
    private suspend fun budget(job: Job, rows: SliceStore, progress: Progress): Long {
        var left = MAX_SLICE_BYTES - progress.size
        if (job.unpinned) {
            // The store total already holds the size that this slice committed last.
            val total = guarded(storeFailures) { rows.unpinnedBytes() } ?: return 0L
            val others = (total - progress.committed).coerceAtLeast(0L)
            left = minOf(left, UNPINNED_CAP_BYTES - others - progress.size)
        }
        return left.coerceAtLeast(0L)
    }

    /** Requests the window [fromNs] to [toNs] and passes its bytes to [sink]. */
    private suspend fun fetch(frames: QmdlBridge, fromNs: Long, toNs: Long, maxBytes: Long, sink: (ByteString) -> Unit): Fetch {
        val id = nextRequestId()
        val request = QmdlWindowRequest(
            request_id = id,
            version = PROTOCOL_VERSION,
            from_elapsed_ns = fromNs,
            to_elapsed_ns = toNs,
            max_bytes = maxBytes,
        )
        var wrote = false
        var expected = 0
        var total = 0L
        return try {
            val last = frames.window(request).firstOrNull { chunk ->
                if (chunk.request_id != id) throw StreamFault(Fault.PROTOCOL)
                when (chunk.status) {
                    ExtStatus.EXT_STATUS_OK -> Unit
                    ExtStatus.EXT_STATUS_NOT_FOUND -> throw StreamFault(Fault.EMPTY)
                    ExtStatus.EXT_STATUS_TOO_LARGE, ExtStatus.EXT_STATUS_REFUSED, ExtStatus.EXT_STATUS_UNSUPPORTED ->
                        throw StreamFault(Fault.PERMANENT)
                    else -> throw StreamFault(Fault.TRANSIENT)
                }
                val size = chunk.data_.size
                if (chunk.index != expected || size > MAX_CHUNK_BYTES || total + size > maxBytes) {
                    throw StreamFault(Fault.PROTOCOL)
                }
                if (size > 0) {
                    sink(chunk.data_)
                    wrote = true
                }
                total += size
                expected++
                if (chunk.last && chunk.total_bytes != total) throw StreamFault(Fault.PROTOCOL)
                chunk.last
            }
            when {
                last != null -> Fetch.DONE
                else -> failure()
            }
        } catch (e: StreamFault) {
            when {
                e.fault == Fault.EMPTY && !wrote -> Fetch.DONE
                e.fault == Fault.PERMANENT -> {
                    bridgeFailures.incrementAndGet()
                    Fetch.STOP
                }
                else -> failure()
            }
        } catch (e: SinkFailure) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            failure()
        }
    }

    /**
     * A failed request. The slice ends and is marked shortened. It is counted, not asked for again:
     * a second request after bytes would write them after a cut frame. A slice with no byte fails.
     */
    private fun failure(): Fetch {
        bridgeFailures.incrementAndGet()
        return Fetch.STOP
    }

    private suspend fun finishComplete(rows: SliceStore, row: SliceRow, progress: Progress, sha: String, job: Job) {
        val done = row.copy(
            toMs = wallAt(progress.lastNs.coerceAtLeast(job.fromNs)),
            sizeBytes = progress.size,
            sha256 = sha,
            state = SliceKeys.STATE_COMPLETE,
        )
        guarded(storeFailures) { rows.update(done) }
        completed.incrementAndGet()
        if (progress.shortened || progress.lastNs < job.end.value) shortened.incrementAndGet()
    }

    private suspend fun finishFailed(disk: SliceFiles, rows: SliceStore, row: SliceRow) {
        guarded(storeFailures) { disk.delete(row.fileName) }
        guarded(storeFailures) { rows.update(row.copy(sizeBytes = 0L, sha256 = "", state = SliceKeys.STATE_FAILED)) }
        failed.incrementAndGet()
    }

    /** Closes [out]. Returns false when closing failed, so the file is not complete. */
    private fun closeQuietly(out: OutputStream): Boolean = try {
        out.close()
        true
    } catch (e: IOException) {
        false
    }

    /** The wall-clock time of the elapsed time [ns], from the current pair of clocks. */
    private fun wallAt(ns: Long): Long = (clock.wallMs() - (clock.elapsedNs() - ns) / NS_PER_MS).coerceAtLeast(0L)

    private fun nextRequestId(): Long = requestIds.updateAndGet { if (it == Long.MAX_VALUE) 1L else it + 1L }

    private suspend fun <T> guarded(counter: AtomicLong, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        counter.incrementAndGet()
        null
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }

    private fun saturatingAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    companion object {
        /** The catalog ID of the raw modem log capability. */
        val DIAG_RAW: CapabilityId = CapabilityId("obs.raw.diag")

        /** The margin before the first and after the last activity of an incident slice. */
        const val MARGIN_MS: Long = 5L * 60 * 1_000

        /** The time between two appends of a slice in progress. */
        const val APPEND_EVERY_FRAMES: Long = 2_000L

        /** The largest look-back of an on-demand slice. */
        const val MAX_LOOK_BACK_MS: Long = 30L * 60 * 1_000

        /** The longest on-demand slice. */
        const val MAX_ON_DEMAND_MS: Long = 60L * 60 * 1_000

        /** The cap of all slices that belong to no incident: 500 MiB, as the store retention. */
        const val UNPINNED_CAP_BYTES: Long = 500L * 1024 * 1024

        /** The largest single slice. */
        const val MAX_SLICE_BYTES: Long = 256L * 1024 * 1024

        /** The largest answer chunk that the writer accepts. */
        const val MAX_CHUNK_BYTES: Int = 4 * 1024 * 1024

        /** The protocol version of the bridge messages. */
        const val PROTOCOL_VERSION: Int = 1

        /** The most incidents that the writer remembers as sliced in one run. */
        const val MAX_REMEMBERED: Int = 512

        private const val NS_PER_MS: Long = 1_000_000L
        private const val MARGIN_NS: Long = MARGIN_MS * NS_PER_MS
        private const val SHA_256 = "SHA-256"
        private const val BYTE_MASK = 0xFF
    }
}
