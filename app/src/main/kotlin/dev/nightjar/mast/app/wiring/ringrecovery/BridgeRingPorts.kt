package dev.nightjar.mast.app.wiring.ringrecovery

import dev.nightjar.mast.app.wiring.recorder.SimIdTable
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.events.EventRowMapper
import dev.nightjar.mast.recorder.events.RecordedEvent
import dev.nightjar.mast.recorder.runtime.BootIdSource
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.recovery.RingReplay
import dev.nightjar.mast.store.recovery.RingReplayResult
import dev.nightjar.mast.store.wipe.BridgeRingClearer
import kotlinx.coroutines.CancellationException
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RingClear
import javax.inject.Provider
import nightjar.contract.v1.RingReplay as RingReplayRequest

/**
 * Asks the bridge to send its whole event ring again, and turns each event into a store row.
 *
 * The rows go to the sink part by part while the bridge sends them, so a large ring is never held
 * in memory. The ring survives a reboot but does not keep the boot of each event, so the boot is
 * judged from the event times: an event whose elapsed time is after the elapsed time now, or whose
 * wall time minus its elapsed time is more than [BOOT_TOLERANCE_MS] away from the start of this boot,
 * is from an earlier boot and gets the boot ID "unknown" (its own boot ID is not recoverable).
 * Every other event gets the current boot ID. A cell key is not kept in the ring either, so the
 * rows have none.
 *
 * A replay that does not finish throws, so the recovery reports that it had no ring history.
 */
class BridgeRingReplay(
    private val requests: Provider<BridgeRequests>,
    private val bootIds: BootIdSource,
    private val sims: SimIdTable,
    private val clock: Clock,
) : RingReplay {

    override suspend fun replayAll(sink: suspend (List<EventRow>) -> Unit): RingReplayResult {
        val bootId = bootIds.read() ?: RecordedEvent.UNKNOWN_BOOT_ID
        val nowElapsedNs = clock.elapsedNs()
        val bootStartMs = clock.wallMs() - nowElapsedNs / NANOS_PER_MS
        sims.awaitLoaded()
        var events = 0L
        var oldestMs: Long? = null
        val request = RingReplayRequest(version = REQUEST_VERSION, from_seq = 0L, to_seq = ALL_SEQ)
        val reply = requests.get().sendRingReplay(request, 0L) { part ->
            val rows = part.map { rowOf(it, bootIdOf(it, bootId, nowElapsedNs, bootStartMs)) }
            if (rows.isNotEmpty()) {
                events += rows.size
                val first = rows.minOf { it.tsMs }
                oldestMs = oldestMs?.let { minOf(it, first) } ?: first
                sink(rows)
            }
        }
        return when (reply) {
            is BridgeReply.Answered -> {
                val last = reply.value
                check(last.status == ExtStatus.EXT_STATUS_OK) { "the bridge refused the ring replay: ${last.error_code}" }
                RingReplayResult(events = events, oldestTsMs = oldestMs, missing = last.missing.coerceAtLeast(0L))
            }
            is BridgeReply.NotSent -> error("ring replay not sent: ${reply.reason}")
            is BridgeReply.Unknown -> error("ring replay not finished: ${reply.reason}")
        }
    }

    /** The boot ID of [event]: [current] when it fits this boot, else the unknown boot ID. */
    private fun bootIdOf(event: NormalizedEvent, current: String, nowElapsedNs: Long, bootStartMs: Long): String {
        if (event.ts_elapsed_ns > nowElapsedNs) return RecordedEvent.UNKNOWN_BOOT_ID
        if (event.ts_wall_ms <= 0L || event.ts_elapsed_ns <= 0L) return current
        val eventBootStartMs = event.ts_wall_ms - event.ts_elapsed_ns / NANOS_PER_MS
        val off = eventBootStartMs - bootStartMs
        return if (off in -BOOT_TOLERANCE_MS..BOOT_TOLERANCE_MS) current else RecordedEvent.UNKNOWN_BOOT_ID
    }

    private fun rowOf(event: NormalizedEvent, bootId: String): EventRow {
        val recorded = EventRowMapper.map(event, bootId, cellKey = null, nowWallMs = clock.wallMs())
        val simId = sims.simId(recorded.sim)
        return EventRow(
            bootId = recorded.bootId,
            source = recorded.source,
            seq = recorded.seq,
            tsElapsedNs = recorded.tsElapsedNs,
            tsMs = recorded.tsMs,
            simId = simId,
            confidence = recorded.confidence,
            backend = recorded.backend,
            type = recorded.type,
            schemaVersion = recorded.schemaVersion,
            payload = Blob.of(recorded.payload.toByteArray()),
            rawRefs = recorded.rawRefs?.let { Blob.of(it.toByteArray()) },
            qdbRef = null,
            cellKey = null,
        )
    }

    private companion object {
        const val REQUEST_VERSION = 1

        /** The largest unsigned 64-bit sequence: "to the newest event". */
        const val ALL_SEQ = -1L
        const val NANOS_PER_MS = 1_000_000L

        /** The wall clock may step (network time, user), so a boot start is judged with this slack. */
        const val BOOT_TOLERANCE_MS = 5L * 60L * 1_000L
    }
}

/**
 * Asks the bridge to empty its event ring, for "Remove all NightJar data". Answers true only when
 * the bridge confirmed it. It never throws for a bridge that does not answer.
 */
class BridgeRingClear(private val requests: Provider<BridgeRequests>) : BridgeRingClearer {

    override suspend fun clearRing(): Boolean = try {
        val reply = requests.get().sendRingClear(RingClear(version = REQUEST_VERSION, up_to_seq = ALL_SEQ), 0L)
        reply is BridgeReply.Answered && reply.value.status == ExtStatus.EXT_STATUS_OK
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        false
    }

    private companion object {
        const val REQUEST_VERSION = 1

        /** The largest unsigned 64-bit sequence: "every event". */
        const val ALL_SEQ = -1L
    }
}
