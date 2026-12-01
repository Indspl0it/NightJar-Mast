package dev.nightjar.mast.oem.oplus.keylog

import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transform
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.FakeBsBlocked
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PagingObserved
import nightjar.contract.v1.Source
import java.util.concurrent.atomic.AtomicLong

/**
 * Turns the OPLUS key-log payloads of the LSPosed hook into normalized events, with the type
 * numbers of the device profile ([types]).
 *
 * Input events and what happens to them:
 * - A raw key-log message ([KeyLogPayload]): its type is looked up in [types]. The fake-base-station
 *   type gives `FakeBsBlocked{arfcn = errcode}`. The frequent-paging type gives
 *   `PagingObserved{no_dds = true}`, the frequent paging on the SIM that is not the data SIM.
 *   Other types give no event and are counted.
 * - A key-log event that the hook already normalized (a fake-base-station or no-data-SIM paging
 *   body): it passes when the profile names its kind, else it is dropped and counted.
 * - Another generic event of the key-log source: it passes unchanged (raw research fields).
 * - Any other event: it is dropped and counted. The key-log path carries only key-log events.
 *
 * Every published event has source key log, confidence high and backend `oplus`. The hook's
 * sequence number, SIM and times are kept. Thread safe: the state is only the drop counters.
 */
class KeyLogEventTranslator(private val types: KeyLogTypes) {
    private val unknownTypes = AtomicLong()
    private val notNamed = AtomicLong()
    private val foreign = AtomicLong()

    /** Raw messages whose type the profile does not name. */
    val unknownTypeCount: Long get() = unknownTypes.get()

    /** Already normalized events of a kind that the profile does not name. */
    val notNamedCount: Long get() = notNamed.get()

    /** Events that are not key-log events. */
    val foreignCount: Long get() = foreign.get()

    /** The events for one raw key-log [payload]. Empty when the profile names no kind for its type. */
    fun translate(payload: KeyLogPayload): List<NormalizedEvent> {
        val kind = types.kindOf(payload.type)
        if (kind == null) {
            unknownTypes.incrementAndGet()
            return emptyList()
        }
        val base = NormalizedEvent(
            seq = payload.seq,
            ts_elapsed_ns = payload.elapsedNanos,
            sim = payload.sim,
            source = Source.SOURCE_OKL,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = BACKEND,
            ts_wall_ms = payload.wallMillis,
        )
        val event = when (kind) {
            KeyLogKind.FAKE_BS_BLOCKED -> base.copy(fake_bs_blocked = fakeBsBlocked(payload.errcode))
            KeyLogKind.FREQUENT_PAGING -> base.copy(paging_observed = frequentPaging())
        }
        return listOf(event)
    }

    /** The events for one hook [event]. See the class description for each input kind. */
    fun translate(event: NormalizedEvent): List<NormalizedEvent> {
        if (event.source != Source.SOURCE_OKL) return dropForeign()
        KeyLogPayload.fromEvent(event)?.let { return translate(it) }
        val kind = when {
            event.fake_bs_blocked != null -> KeyLogKind.FAKE_BS_BLOCKED
            event.paging_observed?.no_dds == true -> KeyLogKind.FREQUENT_PAGING
            event.generic_event != null -> return listOf(stamp(event))
            else -> return dropForeign()
        }
        if (!types.names(kind)) {
            notNamed.incrementAndGet()
            return emptyList()
        }
        return listOf(stamp(event))
    }

    /** The translated events of a stream of hook events, in input order. */
    fun translate(hookEvents: Flow<NormalizedEvent>): Flow<NormalizedEvent> = hookEvents.transform { event ->
        for (out in translate(event)) emit(out)
    }

    private fun dropForeign(): List<NormalizedEvent> {
        foreign.incrementAndGet()
        return emptyList()
    }

    private fun stamp(event: NormalizedEvent): NormalizedEvent = event.copy(
        sim = if (event.sim in 0..KeyLogPayload.MAX_SIM) event.sim else -1,
        source = Source.SOURCE_OKL,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = BACKEND,
    )

    internal companion object {
        const val BACKEND = OplusExtension.VENDOR

        fun fakeBsBlocked(arfcn: Int): FakeBsBlocked = FakeBsBlocked(
            // The key log carries a modem network-type code with no known mapping. Unspecified is honest.
            net_type = NetType.NET_TYPE_UNSPECIFIED,
            arfcn = arfcn,
        )

        fun frequentPaging(): PagingObserved = PagingObserved(
            net_type = NetType.NET_TYPE_UNSPECIFIED,
            // The modem counts paging that is addressed to this SIM.
            matched_self = true,
            followed_by = PagingObserved.FollowedBy.FOLLOWED_BY_NONE,
            no_dds = true,
        )
    }
}
