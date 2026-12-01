package dev.nightjar.mast.store.export.html

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.store.export.chain.JsonArray
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.chain.JsonValue
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.collect.RecordType
import dev.nightjar.mast.store.export.redact.MASK
import dev.nightjar.mast.store.export.redact.RedactionProfile

/**
 * Builds the [SummaryModel] from the records of a bundle.
 *
 * Give it the records after the redaction engine, the same records that go into the hash chain, so
 * the summary never shows more than the records do. The builder adds a second guard: it copies only
 * checked codes, numbers, times and network names into the model. A code that is not a short
 * lower-case word, or that holds a long digit run, becomes [OTHER]. A network code is kept only in
 * the `MCC-MNC` form. No free text and no cell number reaches the summary.
 *
 * Bad or missing fields never throw: an incident without a usable ID or open time is left out, and
 * every other missing value becomes "not known".
 */
object SummaryModelBuilder {

    /** The code that replaces an unknown or unsafe code. */
    const val OTHER: String = "other"

    /** The time before the incident and after it that the incident chart shows. */
    const val CHART_MARGIN_MS: Long = 10L * 60 * 1_000

    /** The most ladder points of one chart. */
    const val MAX_LADDER_POINTS: Int = 500

    /** The most incidents in one summary. */
    const val MAX_INCIDENTS: Int = 1_000

    /** The most actions shown for one incident. */
    const val MAX_ACTIONS: Int = 50

    private val CODE = Regex("^[a-z][a-z0-9_]{0,63}$")
    private val LONG_DIGITS = Regex("[0-9]{6,}")
    private val PLMN = Regex("^[0-9]{3}-[0-9]{2,3}$")

    /**
     * The summary of [records].
     *
     * @param records the redacted records of the bundle, in any order.
     * @param redaction the redaction profile of the bundle.
     * @param createdMs when the bundle was made.
     * @param fromMs the start of a range selection, or null.
     * @param toMs the end of a range selection, or null.
     * @param chainHead the hash of the last record, or null.
     * @param recordCount the number of records in the bundle (the manifest count). It defaults to
     *   the number of [records], which holds only the records that the summary needs.
     * @param deviceModel the device model name, or null. A name that is long, or holds a run of 6 digits or
     *   a character outside letters, digits, space and `-_.+/`, is left out.
     */
    fun build(
        records: List<CollectedRecord>,
        redaction: RedactionProfile = RedactionProfile.DEFAULT,
        createdMs: Long,
        fromMs: Long? = null,
        toMs: Long? = null,
        chainHead: String? = null,
        recordCount: Long? = null,
        deviceModel: String? = null,
    ): SummaryModel {
        val findingsByIncident = records.asSequence()
            .filter { it.type == RecordType.FINDING }
            .mapNotNull { r -> long(r.data, "incident_id")?.let { it to r.data } }
            .groupBy({ it.first }, { it.second })
        val events = records.filter { it.type == RecordType.EVENT }.map { it.data }
        val incidents = records.asSequence()
            .filter { it.type == RecordType.INCIDENT }
            .mapNotNull { incident(it.data, findingsByIncident, events) }
            .distinctBy { it.id }
            .sortedWith(compareBy<IncidentSummary> { it.openedMs }.thenBy { it.id })
            .take(MAX_INCIDENTS)
            .toList()
        return SummaryModel(
            createdMs = createdMs,
            fromMs = fromMs,
            toMs = toMs,
            redaction = redaction,
            recordCount = recordCount ?: records.size.toLong(),
            chainHead = chainHead?.takeIf { HEX.matches(it) },
            incidents = incidents,
            deviceModel = deviceModel?.trim()?.takeIf { MODEL.matches(it) && !LONG_DIGITS.containsMatchIn(it) },
        )
    }

    private val MODEL = Regex("^[A-Za-z0-9][A-Za-z0-9 _.+/-]{0,63}$")
    private val HEX = Regex("^[0-9a-f]{1,128}$")

    private fun incident(
        data: JsonObject,
        findingsByIncident: Map<Long, List<JsonObject>>,
        events: List<JsonObject>,
    ): IncidentSummary? {
        val id = long(data, "id") ?: return null
        val opened = long(data, "opened_ms") ?: return null
        val closed = long(data, "closed_ms")
        val last = long(data, "last_ms")
        val open = string(data, "state")?.let { it == "open" } ?: (closed == null)
        val end = maxOf(opened, closed ?: last ?: opened)
        val findings = findingsByIncident[id].orEmpty()
        val simIds = array(data, "sim_ids").mapNotNull { (it as? JsonInt)?.value }.distinct().sorted()
        // The chart shows only the SIMs of the incident. Another SIM on another network would
        // interleave with it and the ladder would jump between the two.
        val ownEvents = onSims(events, simIds, "sim_id")
        val ownFindings = onSims(findings, simIds, "sim_id")
        val cellKey = string(data, "primary_cell_key")
            ?: array(data, "cells").firstNotNullOfOrNull { (it as? JsonObject)?.let { c -> string(c, "cell_key") } }
        val kind = code(string(data, "kind"))
        val chart = ladder(opened, end, ownEvents, ownFindings)
        return IncidentSummary(
            id = id,
            kindKey = kind,
            verdict = SummaryVerdict.of(long(data, "verdict")),
            simIds = simIds,
            network = network(cellKey),
            openedMs = opened,
            endMs = end,
            open = open,
            chart = chart,
            evidence = weights(findings),
            actions = array(data, "actions").asSequence()
                .mapNotNull { it as? JsonObject }
                .mapNotNull { a ->
                    val ts = long(a, "ts_ms") ?: return@mapNotNull null
                    ActionSummary(code(string(a, "feature_id")), code(string(a, "outcome")), ts)
                }
                .sortedBy { it.tsMs }
                .take(MAX_ACTIONS)
                .toList(),
        )
    }

    /**
     * The records of [all] that belong to one of [simIds]. An incident without SIMs keeps every
     * record. A record without a SIM does not belong to a SIM, so it is left out.
     */
    private fun onSims(all: List<JsonObject>, simIds: List<Long>, key: String): List<JsonObject> =
        if (simIds.isEmpty()) all else all.filter { r -> long(r, key)?.let { it in simIds } == true }

    /** A cell key of the default redaction: the cell ID is the mask and its last 2 digits. */
    private val MASKED_GLOBAL_KEY = Regex(
        "^(${CellKeys.NET_TYPES.joinToString("|")}):[0-9]{3}-[0-9]{2,3}:[0-9]+:${Regex.escape(MASK)}[0-9]{0,2}$",
    )

    /**
     * The network type of [key], or null when it is not a cell key. A key with a masked cell ID
     * (the default redaction) counts, so the summary still shows the network.
     */
    private fun netTypeOfKey(key: String): String? =
        if (CellKeys.isValid(key) || MASKED_GLOBAL_KEY.matches(key)) key.substringBefore(':') else null

    /** The network of [cellKey]: its type and, for a global key, its `MCC-MNC`. */
    fun network(cellKey: String?): NetworkLabel {
        val net = cellKey?.let(::netTypeOfKey) ?: return NetworkLabel(null, null)
        val level = NetLevel.ofCellKeyNet(net)
        val plmn = cellKey.split(':').getOrNull(1)?.takeIf { PLMN.matches(it) }
        return NetworkLabel(level, plmn)
    }

    private fun ladder(opened: Long, end: Long, events: List<JsonObject>, findings: List<JsonObject>): StoryChart {
        val from = saturatingMinus(opened, CHART_MARGIN_MS)
        val to = saturatingPlus(end, CHART_MARGIN_MS)
        val raw = (events + findings).mapNotNull { r ->
            val ts = long(r, "ts_ms") ?: return@mapNotNull null
            if (ts < from || ts > to) return@mapNotNull null
            val net = string(r, "cell_key")?.let(::netTypeOfKey) ?: return@mapNotNull null
            val level = NetLevel.ofCellKeyNet(net) ?: return@mapNotNull null
            LadderPoint(ts, level)
        }.sortedWith(compareBy<LadderPoint> { it.tsMs }.thenBy { it.level.rank })
        val changes = ArrayList<LadderPoint>()
        for (p in raw) if (changes.lastOrNull()?.level != p.level) changes += p
        if (changes.isEmpty() || to <= from) return StoryChart.None
        return StoryChart.Ladder(from, to, thin(changes))
    }

    /** At most [MAX_LADDER_POINTS] points, spread evenly; the first and the last stay. */
    private fun thin(points: List<LadderPoint>): List<LadderPoint> {
        if (points.size <= MAX_LADDER_POINTS) return points
        val step = (points.size - 1).toDouble() / (MAX_LADDER_POINTS - 1)
        return (0 until MAX_LADDER_POINTS).map { points[(it * step).toInt().coerceAtMost(points.size - 1)] }
            .fold(ArrayList<LadderPoint>()) { acc, p ->
                if (acc.lastOrNull()?.level != p.level) acc.add(p)
                acc
            }
    }

    private fun weights(findings: List<JsonObject>): EvidenceWeights {
        var strong = 0
        var medium = 0
        var weak = 0
        for (f in findings) {
            when (string(f, "strength")) {
                "strong" -> strong++
                "medium" -> medium++
                "weak" -> weak++
            }
        }
        return EvidenceWeights(strong, medium, weak)
    }

    /** [value] when it is a safe short code, else [OTHER]. */
    fun code(value: String?): String =
        if (value != null && CODE.matches(value) && !LONG_DIGITS.containsMatchIn(value)) value else OTHER

    private fun long(o: JsonObject, key: String): Long? = (o.fields[key] as? JsonInt)?.value

    private fun string(o: JsonObject, key: String): String? = (o.fields[key] as? JsonString)?.value

    private fun array(o: JsonObject, key: String): List<JsonValue> = (o.fields[key] as? JsonArray)?.items.orEmpty()

    private fun saturatingMinus(a: Long, b: Long): Long = if (a < Long.MIN_VALUE + b) Long.MIN_VALUE else a - b

    private fun saturatingPlus(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}
