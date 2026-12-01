package dev.nightjar.mast.recorder.raw

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.recorder.events.RecordedEvent
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.RawFrameRead
import nightjar.contract.v1.RawFrameReadResult
import java.util.Optional
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The counters of the raw frame copier. Every frame or event that the copier does not copy is
 * counted in one of them.
 *
 * @property copiedFrames frames written with their bytes.
 * @property unavailableFrames frames written as unavailable, without bytes: the ring overwrote
 *   them first, or their source is unknown.
 * @property unknownSourceFrames the part of [unavailableFrames] that the bridge sent with no known
 *   source, so no codec fits their bytes.
 * @property missingEvents evidence events that the store did not hold while an open incident
 *   named them. They are counted when the last incident that names them closes.
 * @property unknownBootRefs references of events recorded without a boot ID. The bridge cannot
 *   find them.
 * @property abandonedRefs references not copied while an open incident needed them (the bridge or
 *   the store kept failing). They are counted when the last incident that needs them closes.
 * @property rejectedItems bridge items that were too large or that the request did not ask for.
 * @property droppedPending events or references dropped because a pending queue was full.
 * @property bridgeFailures bridge reads that failed or returned a status other than OK.
 * @property storeFailures store calls that failed.
 */
data class RawCopyStats(
    val copiedFrames: Long,
    val unavailableFrames: Long,
    val unknownSourceFrames: Long,
    val missingEvents: Long,
    val unknownBootRefs: Long,
    val abandonedRefs: Long,
    val rejectedItems: Long,
    val droppedPending: Long,
    val bridgeFailures: Long,
    val storeFailures: Long,
)

/**
 * The outside events that can change the outcome of a copy that waits. The app binds it. Each flow
 * emits only for events after its collection starts, never for the state at that moment.
 */
interface RawCopyTriggers {
    /** One element each time a new bridge session comes up: a failed bridge read can work now. */
    fun bridgeSessions(): Flow<Unit>

    /**
     * The wall time (`tsMs`) of the newest row of the events table: once when the collection
     * starts, then each time the store commits new rows. An evidence event that a lookup missed can
     * be there now, and a failed store call can work now.
     */
    fun eventCommits(): Flow<Long>
}

/**
 * Copies the raw frames behind the evidence of each incident from the bridge ring into
 * raw_frames, so they stay when the ring wraps.
 *
 * - Every open incident is pinned (an "info" incident by its evidence only), so the copier copies
 *   the frames of the evidence of every open incident.
 * - The evidence events can reach the store after the incident opens. An event that the store
 *   does not hold yet stays pending and is looked up again at the next event that can change the
 *   outcome (see below). The store writes events in arrival order, so once it commits an event
 *   stamped [ORDER_SLACK_MS] after the finding that names a missing event, that event was not
 *   stored (the write queue dropped it): it is counted in [RawCopyStats.missingEvents] and not
 *   looked up again.
 * - A frame that the ring no longer holds (the bridge answers "not found") is written as
 *   unavailable, without bytes. The other frames of the snapshot are still copied.
 * - A failed bridge read or store call keeps the frame pending; it is tried again at the next
 *   event that can change the outcome. There is no attempt limit: a bridge restart during an
 *   attack never makes the copier give up the frames.
 * - Pending events and frames are bounded by [MAX_PENDING_SEQS] and [MAX_PENDING_REFS] (oldest
 *   dropped and counted). They also end when no open incident names them any more: then they are
 *   counted in [RawCopyStats.missingEvents] or [RawCopyStats.abandonedRefs]. So work stops when
 *   the incident closes.
 * - A frame that already has a row is not read again.
 * - The events that try again: a change of the open incidents (the incident store emits again);
 *   a call of [retryNow] (the app calls it when it comes to the foreground, the user unlocks the
 *   phone or a bridge session comes up); a new bridge session ([RawCopyTriggers.bridgeSessions]);
 *   and a commit of the events table ([RawCopyTriggers.eventCommits]) while a missing event can
 *   still arrive, or once after a store call failed. The trigger flows are collected only while
 *   something is pending. There is no timer, so an idle copier does not wake the phone.
 *
 * The copier only reads from the bridge ring. It never writes to the modem.
 */
@Singleton
class RawFrameCopier(
    private val incidents: IncidentStore,
    private val bridge: RawFrameBridge?,
    private val store: RawFrameStore?,
    private val triggers: RawCopyTriggers? = null,
) : RecorderComponent {

    @Inject
    constructor(
        incidents: IncidentStore,
        bridge: Optional<RawFrameBridge>,
        store: Optional<RawFrameStore>,
        triggers: Optional<RawCopyTriggers>,
    ) : this(incidents, bridge.orElse(null), store.orElse(null), triggers.orElse(null))

    override val name: String = "raw_frame_copier"

    /** One frame of one boot. */
    private data class RefKey(val bootId: String, val rawRef: Long)

    /** A frame that waits for its copy, and the evidence events that name it. */
    private class PendingRef(val tsMs: Long, val eventType: Int, val seqs: MutableSet<Long>)

    /** Why the copier wakes outside an incident change. */
    private sealed interface Wake {
        object Resume : Wake
        object BridgeSession : Wake
        class EventCommit(val newestTsMs: Long) : Wake
    }

    private val lock = Mutex()
    private val handledSeqs = LinkedHashSet<Long>()

    // Pending evidence events: sequence number to the latest time of a finding that names it.
    private val pendingSeqs = LinkedHashMap<Long, Long>()
    private val pendingRefs = LinkedHashMap<RefKey, PendingRef>()
    private val doneRefs = LinkedHashSet<RefKey>()
    private val hasPending = MutableStateFlow(false)
    private val retryWakes = Channel<Unit>(Channel.CONFLATED)
    private val requestIds = AtomicLong(0L)

    // Guarded by lock. Set when a store call failed: the next commit of the events table shows the
    // store writes again, so it tries once.
    private var storeFailed = false

    private val copied = AtomicLong(0L)
    private val unavailable = AtomicLong(0L)
    private val unknownSource = AtomicLong(0L)
    private val missingEvents = AtomicLong(0L)
    private val unknownBoot = AtomicLong(0L)
    private val abandoned = AtomicLong(0L)
    private val rejected = AtomicLong(0L)
    private val dropped = AtomicLong(0L)
    private val bridgeFailures = AtomicLong(0L)
    private val storeFailures = AtomicLong(0L)

    /** The counters so far. */
    fun stats(): RawCopyStats = RawCopyStats(
        copiedFrames = copied.get(),
        unavailableFrames = unavailable.get(),
        unknownSourceFrames = unknownSource.get(),
        missingEvents = missingEvents.get(),
        unknownBootRefs = unknownBoot.get(),
        abandonedRefs = abandoned.get(),
        rejectedItems = rejected.get(),
        droppedPending = dropped.get(),
        bridgeFailures = bridgeFailures.get(),
        storeFailures = storeFailures.get(),
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun run() {
        // Without the bridge or the store there is nothing to copy; the component is done.
        if (bridge == null || store == null) return
        coroutineScope {
            val outside = triggers
            // The trigger sources run only while something waits, so an idle copier costs nothing.
            val sources: Flow<Wake> = if (outside == null) {
                emptyFlow()
            } else {
                hasPending.flatMapLatest { waiting ->
                    if (!waiting) {
                        emptyFlow()
                    } else {
                        merge(
                            outside.bridgeSessions().map { Wake.BridgeSession },
                            outside.eventCommits().map { Wake.EventCommit(it) },
                        )
                    }
                }
            }
            val retry = launch {
                merge(sources, retryWakes.receiveAsFlow().map { Wake.Resume }).collect { onWake(it) }
            }
            try {
                incidents.observeOpen().collect { onOpen(it) }
            } finally {
                retry.cancel()
            }
        }
    }

    /** Asks for one more try of the pending frames. For example when the bridge connects. */
    fun retryNow() {
        retryWakes.trySend(Unit)
    }

    /**
     * Copies the frames of the evidence of [open] that are not copied yet. [open] is the full list
     * of open incidents: pending events and frames that no incident in it names are released.
     */
    suspend fun onOpen(open: List<Incident>) {
        val frames = bridge ?: return
        val rows = store ?: return
        lock.withLock {
            // Each named event, with the latest time of a finding that names it.
            val wanted = LinkedHashMap<Long, Long>()
            for (incident in open) {
                for (finding in incident.signals) {
                    for (seq in finding.evidenceSeqs) wanted.merge(seq, finding.tsEpochMs, ::maxOf)
                }
            }
            releaseLocked(wanted.keys)
            for ((seq, findingMs) in wanted) {
                if (seq in handledSeqs) continue
                val known = pendingSeqs[seq]
                if (known == null) addPendingSeq(seq, findingMs) else if (findingMs > known) pendingSeqs[seq] = findingMs
            }
            stepLocked(frames, rows)
        }
    }

    /** Tries the pending lookups and reads again. The wake events call it; tests call it too. */
    suspend fun retryPending() {
        val frames = bridge ?: return
        val rows = store ?: return
        lock.withLock { stepLocked(frames, rows) }
    }

    /** True while lookups or reads wait for an event. */
    val pending: Boolean get() = hasPending.value

    private suspend fun onWake(wake: Wake) {
        val frames = bridge ?: return
        val rows = store ?: return
        lock.withLock {
            if (pendingSeqs.isEmpty() && pendingRefs.isEmpty()) return@withLock
            if (wake !is Wake.EventCommit) {
                stepLocked(frames, rows)
                return@withLock
            }
            // A commit helps when a lookup waits (the missing event may be stored now, and a lookup
            // that the store passed ends as missing) or after a store call failed. Frames that wait
            // only for the bridge do not wake on a store commit.
            if (pendingSeqs.isEmpty() && !storeFailed) return@withLock
            storeFailed = false
            stepLocked(frames, rows)
            // A lookup that failed in this wake did not look: do not count its events as missing.
            if (!storeFailed) expireLocked(wake.newestTsMs)
            hasPending.value = pendingSeqs.isNotEmpty() || pendingRefs.isNotEmpty()
        }
    }

    private suspend fun stepLocked(frames: RawFrameBridge, rows: RawFrameStore) {
        lookupLocked(rows)
        readLocked(frames, rows)
        hasPending.value = pendingSeqs.isNotEmpty() || pendingRefs.isNotEmpty()
        if (!hasPending.value) storeFailed = false
    }

    /** True when the store committed an event stamped well after the finding at [findingMs]. */
    private fun passed(findingMs: Long, newestTsMs: Long): Boolean =
        findingMs <= Long.MAX_VALUE - ORDER_SLACK_MS && newestTsMs >= findingMs + ORDER_SLACK_MS

    /**
     * Ends the lookups of the pending events that the store has passed (see [passed]) after a
     * lookup missed them: the write queue dropped them, so they are counted as missing.
     */
    private fun expireLocked(newestTsMs: Long) {
        val iterator = pendingSeqs.entries.iterator()
        while (iterator.hasNext()) {
            val (seq, findingMs) = iterator.next()
            if (!passed(findingMs, newestTsMs)) continue
            iterator.remove()
            markHandled(seq)
            missingEvents.incrementAndGet()
        }
    }

    /**
     * Releases the pending events and frames that no open incident names any more. They are
     * counted as missing or abandoned: the copy is no longer needed.
     */
    private fun releaseLocked(wanted: Set<Long>) {
        val seqIterator = pendingSeqs.keys.iterator()
        while (seqIterator.hasNext()) {
            if (seqIterator.next() !in wanted) {
                seqIterator.remove()
                missingEvents.incrementAndGet()
            }
        }
        val refIterator = pendingRefs.values.iterator()
        while (refIterator.hasNext()) {
            val waiting = refIterator.next()
            waiting.seqs.retainAll(wanted)
            if (waiting.seqs.isEmpty()) {
                refIterator.remove()
                abandoned.incrementAndGet()
            }
        }
    }

    private suspend fun lookupLocked(rows: RawFrameStore) {
        if (pendingSeqs.isEmpty()) return
        for (chunk in pendingSeqs.keys.toList().chunked(MAX_LOOKUP_BATCH)) {
            val found = guarded(storeFailures) { rows.evidence(chunk) }
            if (found == null) {
                // The store failed: its next commit can change the outcome.
                storeFailed = true
                continue
            }
            val foundSeqs = HashSet<Long>()
            for (event in found) {
                if (event.seq !in pendingSeqs) continue
                foundSeqs += event.seq
                if (event.bootId.isEmpty() || event.bootId == RecordedEvent.UNKNOWN_BOOT_ID) {
                    unknownBoot.addAndGet(event.rawRefs.size.toLong())
                    continue
                }
                for (ref in event.rawRefs) {
                    if (ref < 0) continue
                    val key = RefKey(event.bootId, ref)
                    if (key in doneRefs) continue
                    val waiting = pendingRefs[key]
                    if (waiting != null) {
                        waiting.seqs += event.seq
                    } else {
                        addPendingRef(key, PendingRef(event.tsMs, event.type, hashSetOf(event.seq)))
                    }
                }
            }
            for (seq in chunk) {
                if (seq in foundSeqs) {
                    pendingSeqs.remove(seq)
                    markHandled(seq)
                }
            }
        }
    }

    private suspend fun readLocked(frames: RawFrameBridge, rows: RawFrameStore) {
        if (pendingRefs.isEmpty()) return
        val byBoot = pendingRefs.keys.groupBy { it.bootId }
        for ((bootId, keys) in byBoot) {
            for (chunk in keys.chunked(MAX_REFS_PER_READ)) readChunkLocked(frames, rows, bootId, chunk)
        }
    }

    private suspend fun readChunkLocked(frames: RawFrameBridge, rows: RawFrameStore, bootId: String, chunk: List<RefKey>) {
        val existing = guarded(storeFailures) { rows.existing(bootId, chunk.map { it.rawRef }) }
        if (existing == null) {
            // The frames stay pending; the next commit of the store can change the outcome.
            storeFailed = true
            return
        }
        val toRead = ArrayList<RefKey>(chunk.size)
        for (key in chunk) if (key.rawRef in existing) finish(key) else toRead += key
        if (toRead.isEmpty()) return

        val id = nextRequestId()
        val request = RawFrameRead(request_id = id, version = PROTOCOL_VERSION, boot_id = bootId, raw_refs = toRead.map { it.rawRef })
        val result = guarded(bridgeFailures) { frames.read(request) }
        if (result == null || result.request_id != id || result.status != ExtStatus.EXT_STATUS_OK) {
            // The frames stay pending until a new bridge session, a resume or an incident change.
            if (result != null) bridgeFailures.incrementAndGet()
            return
        }

        val wanted = toRead.mapTo(HashSet()) { it.rawRef }
        val items = HashMap<Long, RawFrameReadResult.Item>()
        for (item in result.items) {
            if (item.raw_ref !in wanted) {
                rejected.incrementAndGet()
                continue
            }
            items.putIfAbsent(item.raw_ref, item)
        }

        val out = ArrayList<CopiedFrame>()
        val written = ArrayList<RefKey>()
        for (key in toRead) {
            val waiting = pendingRefs[key] ?: continue
            val item = items[key.rawRef]
            when {
                // No item, or an item status other than OK or not found: the frame stays pending.
                item == null -> Unit
                item.status == ExtStatus.EXT_STATUS_NOT_FOUND -> {
                    out += unavailableRow(key, waiting, RawFrameClassifier.codecOf(item.source))
                    written += key
                }
                item.status != ExtStatus.EXT_STATUS_OK -> Unit
                item.data_.size > MAX_FRAME_BYTES -> {
                    rejected.incrementAndGet()
                    finish(key)
                }
                else -> {
                    val frameClass = RawFrameClassifier.classify(item.source, item.data_, waiting.eventType)
                    out += if (frameClass == null) {
                        unknownSourceRow(key, waiting)
                    } else {
                        CopiedFrame(
                            bootId = key.bootId,
                            rawRef = key.rawRef,
                            tsMs = waiting.tsMs,
                            codec = frameClass.codec,
                            logCode = frameClass.logCode,
                            identifierBearing = frameClass.identifierBearing,
                            available = true,
                            bytes = frameClass.bytes,
                        )
                    }
                    written += key
                }
            }
        }
        if (out.isEmpty()) return
        if (guarded(storeFailures) { rows.write(out) } != null) {
            for (key in written) finish(key)
            for (row in out) {
                when {
                    row.available -> copied.incrementAndGet()
                    else -> unavailable.incrementAndGet()
                }
            }
        } else {
            // The frames stay pending; the next commit of the store can change the outcome.
            storeFailed = true
        }
    }

    private fun unavailableRow(key: RefKey, waiting: PendingRef, codec: String?): CopiedFrame = CopiedFrame(
        bootId = key.bootId,
        rawRef = key.rawRef,
        tsMs = waiting.tsMs,
        // The bridge may not name the source of a lost frame. DIAG is the default modem log.
        codec = codec ?: RawFrameClassifier.CODEC_DIAG_HDLC,
        logCode = null,
        identifierBearing = RawFrameClassifier.bodyBearsIdentifiers(waiting.eventType),
        available = false,
        bytes = null,
    )

    private fun unknownSourceRow(key: RefKey, waiting: PendingRef): CopiedFrame {
        unknownSource.incrementAndGet()
        return unavailableRow(key, waiting, codec = null).copy(identifierBearing = true)
    }

    private fun finish(key: RefKey) {
        pendingRefs.remove(key)
        if (doneRefs.size >= MAX_DONE_REFS) doneRefs.remove(doneRefs.first())
        doneRefs += key
    }

    private fun markHandled(seq: Long) {
        if (handledSeqs.size >= MAX_HANDLED_SEQS) handledSeqs.remove(handledSeqs.first())
        handledSeqs += seq
    }

    private fun addPendingSeq(seq: Long, findingMs: Long) {
        if (pendingSeqs.size >= MAX_PENDING_SEQS) {
            pendingSeqs.remove(pendingSeqs.keys.first())
            dropped.incrementAndGet()
        }
        // A new event may still be in the store's write queue: a later commit can bring it.
        pendingSeqs[seq] = findingMs
    }

    private fun addPendingRef(key: RefKey, waiting: PendingRef) {
        if (pendingRefs.size >= MAX_PENDING_REFS) {
            pendingRefs.remove(pendingRefs.keys.first())
            dropped.incrementAndGet()
        }
        pendingRefs[key] = waiting
    }

    /** The next request ID. It is never 0. */
    private fun nextRequestId(): Long = requestIds.updateAndGet { if (it == Long.MAX_VALUE) 1L else it + 1L }

    /** Runs [block]; returns null and counts the failure in [counter] when it throws. */
    private suspend fun <T> guarded(counter: AtomicLong, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        counter.incrementAndGet()
        null
    }

    companion object {
        /** The most references in one bridge request. */
        const val MAX_REFS_PER_READ: Int = 256

        /** The most sequence numbers in one store lookup. */
        const val MAX_LOOKUP_BATCH: Int = 512

        /** The largest frame that the copier stores: the largest ring payload. */
        const val MAX_FRAME_BYTES: Int = 1_048_576

        /** The protocol version of the bridge messages. */
        const val PROTOCOL_VERSION: Int = 1

        /** The most evidence events waiting for a lookup. */
        const val MAX_PENDING_SEQS: Int = 4_096

        /** The most frames waiting for a read. */
        const val MAX_PENDING_REFS: Int = 8_192

        /**
         * The store writes events in arrival order. A committed event stamped this long after a
         * finding shows that the store passed the events that the finding names.
         */
        const val ORDER_SLACK_MS: Long = 2_000L

        /** The most evidence events that the copier remembers as handled. */
        const val MAX_HANDLED_SEQS: Int = 16_384

        /** The most frames that the copier remembers as copied. */
        const val MAX_DONE_REFS: Int = 16_384
    }
}
