package dev.nightjar.mast.ui.incident.detail.vm

import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source

/**
 * One modem event, as the plain fields that the technical details need.
 *
 * @property seq the event sequence number.
 * @property type the body name, for example `security_mode_observed`, or `event` when the event has no body.
 * @property highlighted true when a finding of the incident cites the event.
 */
data class EventItem(
    val seq: Long,
    val atMs: Long,
    val source: EventSource,
    val type: String,
    val highlighted: Boolean,
)

/** The way of an event type on the message sequence, or null when it is not a message between phone and cell. */
fun messageWayOf(type: String): MessageWay? = when (type) {
    in FROM_NETWORK -> MessageWay.CELL_TO_PHONE
    in FROM_PHONE -> MessageWay.PHONE_TO_CELL
    else -> null
}

/** The table word of an event source. */
fun Source.toEventSource(): EventSource = when (this) {
    Source.SOURCE_F3, Source.SOURCE_META, Source.SOURCE_OTA, Source.SOURCE_QMI, Source.SOURCE_OKL -> EventSource.MODEM
    Source.SOURCE_APP, Source.SOURCE_USER, Source.SOURCE_BRIDGE -> EventSource.APP
    else -> EventSource.ANDROID
}

/** Converts one normalized event. [highlight] marks the events that the findings cite. */
fun NormalizedEvent.toItem(highlight: Boolean): EventItem {
    val root = parseMessage(toString())
    val body = root.entries.firstOrNull { (key, value) -> key !in HEADER_FIELDS && isMessage(value) }
    return EventItem(
        seq = seq,
        atMs = ts_wall_ms,
        source = source.toEventSource(),
        type = body?.key ?: GENERIC_TYPE,
        highlighted = highlight,
    )
}

/**
 * Parses a Wire `toString()` such as `Name{a=1, b=Other{c=2}, d=[x, y]}` into its top-level
 * fields. Values keep their nested text. Bad text gives an empty map and never throws.
 */
fun parseMessage(text: String): Map<String, String> {
    val open = text.indexOf('{')
    if (open < 0 || !text.endsWith("}")) return emptyMap()
    val inner = text.substring(open + 1, text.length - 1)
    val result = LinkedHashMap<String, String>()
    for (part in splitTopLevel(inner)) {
        val eq = part.indexOf('=')
        if (eq <= 0) continue
        result[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
    }
    return result
}

private fun splitTopLevel(text: String): List<String> {
    val parts = ArrayList<String>()
    var depth = 0
    val current = StringBuilder()
    var index = 0
    while (index < text.length) {
        val c = text[index]
        when {
            c == '{' || c == '[' -> depth++
            c == '}' || c == ']' -> depth = (depth - 1).coerceAtLeast(0)
        }
        if (c == ',' && depth == 0) {
            parts += current.toString()
            current.clear()
            if (text.getOrNull(index + 1) == ' ') index++
        } else {
            current.append(c)
        }
        index++
    }
    if (current.isNotBlank()) parts += current.toString()
    return parts
}

private fun isMessage(value: String): Boolean = value.isNotEmpty() && value[0].isUpperCase() && value.endsWith("}")

private const val GENERIC_TYPE = "event"

private val HEADER_FIELDS = setOf(
    "seq", "ts_elapsed_ns", "sim", "source", "confidence", "backend", "ts_wall_ms", "schema_minor",
    "raw_refs",
)

private val FROM_NETWORK = setOf(
    "identity_requested", "security_mode_observed", "reject_received", "redirect_observed",
    "paging_observed", "location_request", "system_info_observed",
    "network_time_observed",
)

private val FROM_PHONE = setOf("registration_state", "nas_procedure_observed")
