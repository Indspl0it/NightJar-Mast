package dev.nightjar.mast.enforcement.runtime

import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.restore.JournalPages
import kotlinx.coroutines.CancellationException
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Makes transaction IDs. An ID is the wall-clock time in microseconds, or one more than the last
 * ID when the clock did not move or went back. It is never 0 and never repeats in one process.
 *
 * After a restart with the clock set back, the clock time can be below IDs that the journal
 * already holds. [seedFrom] reads the highest ID in the journal once, before the first ID of the
 * process, so the next ID is above it and is not refused as a repeat. The start-up resolution, the
 * runtime and the journal reverter call it. The journal still refuses an ID that it already holds;
 * the change then does not start and the caller reports it.
 *
 * The runtime and every reverter take their IDs from [PROCESS]. Two sources each start at the
 * clock time, so changes and reverts in the same millisecond would get the same ID, and the
 * journal refuses the repeat. A separate instance is only for a caller that owns all IDs of its
 * journal.
 */
class TxnIdSource {
    private val last = AtomicLong(0L)

    /** The journal that this source was seeded from. Null until a seed read the journal. */
    private val seededFrom = AtomicReference<JournalStore?>(null)

    /** The next ID for the wall-clock time [wallMs]. */
    fun next(wallMs: Long): TxnId {
        val base = wallMs.coerceAtLeast(1L).coerceAtMost(Long.MAX_VALUE / MICROS_PER_MILLI) * MICROS_PER_MILLI
        val value = last.updateAndGet { previous -> if (base > previous) base else previous + 1 }
        return TxnId(value)
    }

    /** Makes every later ID greater than [highest]. A lower value changes nothing. */
    fun seed(highest: TxnId) {
        last.accumulateAndGet(highest.value) { current, floor -> maxOf(current, floor) }
    }

    /**
     * Seeds this source from the highest ID in [journal], once per journal: a second call for the
     * same journal returns at once. It reads the whole journal, page by page, because the journal
     * order is by begin time, and a clock that was set back puts a high ID behind newer begin
     * times. Two first calls at the same time both read; the seed keeps the higher value, so that
     * is safe. A journal that cannot be read leaves the source unseeded, and the next caller tries
     * again. Returns true when the source is seeded. It never throws, except on a cancellation.
     */
    suspend fun seedFrom(journal: JournalStore, log: EnforcementLog): Boolean {
        if (seededFrom.get() === journal) return true
        var highest = 0L
        try {
            JournalPages.forEachPage(journal) { page ->
                for (record in page) highest = maxOf(highest, record.txnId.value)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("ids: the journal cannot be read, so the transaction IDs are not seeded.", e)
            return false
        }
        seed(TxnId(highest))
        seededFrom.set(journal)
        return true
    }

    companion object {
        /** The one ID source of the process, shared by the runtime and every reverter. */
        val PROCESS: TxnIdSource = TxnIdSource()

        private const val MICROS_PER_MILLI: Long = 1_000L
    }
}

/** Builds the bus events of transaction steps. */
internal object EnforcementEvents {
    private const val BACKEND: String = "app"
    private const val SCHEMA_MINOR: Int = 0

    /** The event for [phase] of [txn]. The target text never holds a setting value. */
    fun step(
        phase: EnforcementEvent.Phase,
        txn: TxnId,
        facts: ActionFacts,
        target: Target,
        seq: Long,
        elapsedNs: Long,
        wallMs: Long,
    ): NormalizedEvent = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = elapsedNs,
        sim = target.sim.index,
        source = Source.SOURCE_APP,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = BACKEND,
        ts_wall_ms = wallMs.coerceAtLeast(0L),
        schema_minor = SCHEMA_MINOR,
        enforcement_event = EnforcementEvent(
            feature_id = facts.featureId,
            action_id = facts.actionId,
            txn_id = txn.value,
            phase = phase,
            target = targetText(target),
        ),
    )

    /** True when [mechanism] is one that can disturb the radio of another SIM. */
    fun affectsAllSims(mechanism: String, target: Target): Boolean =
        !target.sim.isDevice && mechanism in RadioMechanisms.ALL

    /**
     * The device-wide copy of [event]. The detection scheduler hands a device-wide event to every SIM
     * lane, so the drop detectors of all SIMs see a radio action of NightJar on any SIM and do not
     * read the loss that it causes as an attack.
     */
    fun deviceWide(event: NormalizedEvent, seq: Long): NormalizedEvent =
        event.copy(seq = seq, sim = SimSlot.DEVICE.index)

    /** The journal and event text of [target]: the feature and the SIM slot. */
    fun targetText(target: Target): String = "${target.featureId}/sim${target.sim.index}"
}
