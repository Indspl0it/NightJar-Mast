package dev.nightjar.mast.app.wiring.detectioninputs

import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.CommandOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetworkTimeObserved
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * The network time (NITZ) from the modem, read with the NAS `GetNetworkTime` request through the
 * bridge read list.
 *
 * The modem answers with the last network time that the network sent. The request runs at each
 * trigger (see [TRIGGER_TYPES]: the phone registers or the network sends its system information,
 * the phone clock or zone changes, the app resumes), never on a timer. The network sends its time
 * when the phone attaches or changes network, so these events are when a new time can arrive. A
 * value that differs from the last one is a new network time and gives one `NetworkTimeObserved`
 * event. Its `delta_to_local_ms` is the network time minus the phone's wall clock when the request
 * saw it. The first value after a start is only remembered: it can be hours old, so it would give
 * a false time difference.
 *
 * A reply without a time, a refusal (an older bridge) or a failure waits for the next trigger.
 *
 * Claim: available once a reply held a network time, not verified while the bridge gives no time
 * (no network time received yet, or the bridge is down), unavailable when the bridge refuses the
 * request (an older bridge without this read).
 */
internal object NitzInput {
    val CAPABILITY: CapabilityId = CapabilityId("obs.time.nitz")

    const val NAS_SERVICE: Int = 3
    const val GET_NETWORK_TIME: Int = 0x007D
    const val TIMEOUT_MS: Long = 3_000L

    /** The bus events after which the network can have sent a new time. */
    val TRIGGER_TYPES: Set<EventType> = setOf(EventType.REGISTRATION_STATE, EventType.SYSTEM_INFO_OBSERVED)

    private const val TLV_RESULT: Int = 0x02
    private const val TLV_3GPP2_TIME: Int = 0x10
    private const val TLV_3GPP_TIME: Int = 0x11
    private const val TIME_LEN: Int = 10
    private const val NO_DST: Int = 0xFF
    private const val SEQ_PER_MS: Long = 1_000L
    private const val SEQ_OFFSET: Long = 300L

    /** The SIM of the NAS client of the bridge: the primary subscription. */
    private const val PRIMARY_SIM: Int = 0

    /** One network time: UTC milliseconds, the zone in quarter hours and the daylight saving value. */
    data class NetworkTime(val utcMs: Long, val tzQuarterHours: Int, val dst: Int)

    /** What the last request showed, for the claim. */
    enum class Seen { NOTHING, TIME, NO_TIME, REFUSED }

    fun availability(seen: Seen): Availability = when (seen) {
        Seen.TIME -> probed(CAPABILITY, AvailabilityStatus.AVAILABLE)
        Seen.REFUSED -> probed(CAPABILITY, AvailabilityStatus.UNAVAILABLE)
        Seen.NOTHING, Seen.NO_TIME -> notVerified()
    }

    /**
     * The network time in the response TLVs, or null when the reply has none or reports a failure.
     * The 3GPP time is used first, then the 3GPP2 time. Layout of each: year (u16, little end),
     * month, day, hour, minute, second, day of week, time zone (signed, quarter hours), daylight
     * saving adjustment, radio interface.
     */
    fun parse(tlvs: ByteArray): NetworkTime? {
        val map = HashMap<Int, ByteArray>()
        var i = 0
        while (i + 3 <= tlvs.size) {
            val type = tlvs[i].toInt() and 0xFF
            val len = (tlvs[i + 1].toInt() and 0xFF) or ((tlvs[i + 2].toInt() and 0xFF) shl 8)
            if (i + 3 + len > tlvs.size) return null
            map[type] = tlvs.copyOfRange(i + 3, i + 3 + len)
            i += 3 + len
        }
        val result = map[TLV_RESULT]
        if (result != null && result.size >= 2 && ((result[0].toInt() and 0xFF) or (result[1].toInt() shl 8)) != 0) return null
        val time = map[TLV_3GPP_TIME] ?: map[TLV_3GPP2_TIME] ?: return null
        if (time.size < TIME_LEN) return null
        val year = (time[0].toInt() and 0xFF) or ((time[1].toInt() and 0xFF) shl 8)
        return try {
            val utc = LocalDateTime.of(
                year,
                time[2].toInt() and 0xFF,
                time[3].toInt() and 0xFF,
                time[4].toInt() and 0xFF,
                time[5].toInt() and 0xFF,
                time[6].toInt() and 0xFF,
            ).toInstant(ZoneOffset.UTC).toEpochMilli()
            NetworkTime(utc, time[8].toInt(), (time[9].toInt() and 0xFF).takeIf { it != NO_DST } ?: 0)
        } catch (e: DateTimeException) {
            null
        }
    }

    /** The event for a new network time [time] seen at wall time [nowMs] and elapsed time [nowNs]. */
    fun event(time: NetworkTime, nowMs: Long, nowNs: Long, seq: Long): NormalizedEvent = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = nowNs,
        sim = PRIMARY_SIM,
        source = Source.SOURCE_QMI,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = AppInputClaims.BACKEND,
        ts_wall_ms = nowMs,
        network_time_observed = NetworkTimeObserved(
            tz_offset_quarter_hours = time.tzQuarterHours,
            dst = time.dst,
            delta_to_local_ms = time.utcMs - nowMs,
        ),
    )

    /**
     * Sends [request] (one `GetNetworkTime` request) at each value of [triggers] and emits an event
     * for each new network time. [triggers] gives one value at start and one at each event that
     * can bring a new time. [seen] receives
     * what each request showed.
     */
    fun events(
        request: suspend () -> CommandOutcome,
        wallMs: () -> Long,
        elapsedNs: () -> Long,
        seen: (Seen) -> Unit,
        triggers: Flow<Unit>,
    ): Flow<NormalizedEvent> = flow {
        var last: NetworkTime? = null
        var lastSeq = 0L
        triggers.collect {
            when (val outcome = request()) {
                is CommandOutcome.Success -> {
                    val time = parse(outcome.payload)
                    seen(if (time != null) Seen.TIME else Seen.NO_TIME)
                    if (time != null && time != last) {
                        val previous = last
                        last = time
                        if (previous != null) {
                            val now = wallMs()
                            lastSeq = maxOf(lastSeq + 1, now * SEQ_PER_MS + SEQ_OFFSET)
                            emit(event(time, now, elapsedNs(), lastSeq))
                        }
                    }
                }
                is CommandOutcome.Refused -> seen(Seen.REFUSED)
                is CommandOutcome.Failed -> seen(if ("not_allowed" in outcome.error) Seen.REFUSED else Seen.NO_TIME)
                CommandOutcome.Timeout -> seen(Seen.NO_TIME)
                CommandOutcome.Unsupported -> seen(Seen.REFUSED)
            }
        }
    }
}
