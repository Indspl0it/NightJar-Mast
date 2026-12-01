package dev.nightjar.mast.ui.protect.shield.logs

import dev.nightjar.mast.core.api.event.EventType
import nightjar.contract.v1.ForwardingState
import nightjar.contract.v1.LocationRequest
import nightjar.contract.v1.NormalizedEvent

/** The detector features whose shield sheet shows a log, with the event type each log reads. */
enum class DetectorLog(val featureId: String, val eventType: EventType) {
    /** Call forwarding state per type, with history. */
    FORWARDING("call_forwarding_watchdog", EventType.FORWARDING_STATE),

    /** Location requests: who asked, how, emergency or not, answered or not. */
    LOCATION_REQUESTS("nfw_location_log", EventType.LOCATION_REQUEST),
    ;

    companion object {
        /** The log of [featureId], or null when the feature has no log. */
        fun of(featureId: String): DetectorLog? = entries.firstOrNull { it.featureId == featureId }
    }
}

/** A forwarding type. Barring, waiting and caller-ID services are not forwarding and are not shown. */
enum class ForwardingKind { ALWAYS, WHEN_BUSY, NO_ANSWER, NOT_REACHABLE }

/**
 * One forwarding check.
 *
 * @property active True when forwarding is on, false when off, null when the network gave no usable answer.
 * @property target The masked target from the source, or null when none was given.
 */
data class ForwardingEntry(
    val atMs: Long,
    val simIndex: Int,
    val kind: ForwardingKind,
    val active: Boolean?,
    val target: String?,
)

/** The current state of one forwarding type: the newest successful check, or null when none exists. */
data class ForwardingCurrent(val kind: ForwardingKind, val latest: ForwardingEntry?)

/** Who asked for the location. */
enum class Requestor { CARRIER, PHONE_MAKER, APP, NOT_KNOWN }

/** How the location was asked for. */
enum class LocationProtocol {
    CONTROL_PLANE, USER_PLANE, OLDER_CONTROL_PLANE, SUPL_NETWORK, SUPL_PHONE, OTHER, NOT_KNOWN,
}

/**
 * One location request.
 *
 * @property answered True when the phone answered, false when it did not.
 */
data class LocationEntry(
    val atMs: Long,
    val simIndex: Int,
    val requestor: Requestor,
    val protocol: LocationProtocol,
    val emergency: Boolean,
    val answered: Boolean,
)

/** The maximum log rows a sheet shows. */
const val MAX_LOG_ROWS: Int = 100

/** Forwarding checks from [events], newest first. Other events and non-forwarding services are dropped. */
fun forwardingEntries(events: List<NormalizedEvent>): List<ForwardingEntry> = events
    .mapNotNull { event ->
        val body = event.forwarding_state ?: return@mapNotNull null
        val kind = body.service.toKind() ?: return@mapNotNull null
        ForwardingEntry(
            atMs = event.ts_wall_ms,
            simIndex = event.sim,
            kind = kind,
            active = if (body.result == ForwardingState.Result.RESULT_OK) body.active else null,
            target = body.target_masked.trim().takeIf { it.isNotEmpty() }?.take(MAX_TARGET_CHARS),
        )
    }
    .sortedByDescending { it.atMs }

/** The current state per forwarding type, in a fixed order. A type with no successful check has no state. */
fun forwardingCurrent(entries: List<ForwardingEntry>): List<ForwardingCurrent> = ForwardingKind.entries.map { kind ->
    ForwardingCurrent(kind, entries.filter { it.kind == kind && it.active != null }.maxByOrNull { it.atMs })
}

/** Location requests from [events], newest first. */
fun locationEntries(events: List<NormalizedEvent>): List<LocationEntry> = events
    .mapNotNull { event ->
        val body = event.location_request ?: return@mapNotNull null
        LocationEntry(
            atMs = event.ts_wall_ms,
            simIndex = event.sim,
            requestor = body.requestor_type.toRequestor(),
            protocol = body.protocol.toProtocol(),
            emergency = body.emergency || body.in_emergency_mode,
            answered = body.responded,
        )
    }
    .sortedByDescending { it.atMs }

private fun ForwardingState.Service.toKind(): ForwardingKind? = when (this) {
    ForwardingState.Service.SERVICE_CFU -> ForwardingKind.ALWAYS
    ForwardingState.Service.SERVICE_CFB -> ForwardingKind.WHEN_BUSY
    ForwardingState.Service.SERVICE_CFNRY -> ForwardingKind.NO_ANSWER
    ForwardingState.Service.SERVICE_CFNRC -> ForwardingKind.NOT_REACHABLE
    else -> null
}

private fun LocationRequest.RequestorType.toRequestor(): Requestor = when (this) {
    LocationRequest.RequestorType.REQUESTOR_TYPE_CARRIER -> Requestor.CARRIER
    LocationRequest.RequestorType.REQUESTOR_TYPE_OEM -> Requestor.PHONE_MAKER
    LocationRequest.RequestorType.REQUESTOR_TYPE_APP -> Requestor.APP
    else -> Requestor.NOT_KNOWN
}

private fun LocationRequest.Protocol.toProtocol(): LocationProtocol = when (this) {
    LocationRequest.Protocol.PROTOCOL_LPP_CP -> LocationProtocol.CONTROL_PLANE
    LocationRequest.Protocol.PROTOCOL_LPP_UP -> LocationProtocol.USER_PLANE
    LocationRequest.Protocol.PROTOCOL_RRLP -> LocationProtocol.OLDER_CONTROL_PLANE
    LocationRequest.Protocol.PROTOCOL_SUPL_NI -> LocationProtocol.SUPL_NETWORK
    LocationRequest.Protocol.PROTOCOL_SUPL_SI -> LocationProtocol.SUPL_PHONE
    LocationRequest.Protocol.PROTOCOL_CP_OTHER -> LocationProtocol.OTHER
    else -> LocationProtocol.NOT_KNOWN
}

private const val MAX_TARGET_CHARS = 24
