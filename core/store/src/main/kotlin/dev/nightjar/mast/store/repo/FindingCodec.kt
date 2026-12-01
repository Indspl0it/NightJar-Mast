package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The finding fields that the `findings` table has no column for.
 *
 * @property sim the SIM slot of the finding, also when no `sims` row exists for it.
 * @property incidentType the incident type of the finding.
 * @property phenomenon the observed behaviour.
 * @property tags the behaviour tags.
 * @property clusterKey the tower cluster key.
 * @property rateBased true when the finding comes from a rate.
 * @property confidence the confidence of the evidence.
 * @property evidenceSeqs the event sequence numbers, in finding order, duplicates kept.
 * @property formatArgs the reason placeholder arguments.
 * @property sourceEventSeq the sequence number of the event that triggered the finding, or null
 *   when it is not known. A detail written before this field existed has none.
 * @property sourceEventSource the proto number of the source of that event, or null.
 * @property sourceEventBackend the backend name of that event, or null.
 */
internal data class FindingDetail(
    val sim: SimSlot,
    val incidentType: IncidentType,
    val phenomenon: String,
    val tags: List<String>,
    val clusterKey: String,
    val rateBased: Boolean,
    val confidence: Confidence,
    val evidenceSeqs: List<Long>,
    val formatArgs: List<FindingFormatArg>,
    val sourceEventSeq: Long? = null,
    val sourceEventSource: Int? = null,
    val sourceEventBackend: String? = null,
)

/** The decoded `gates_evaluated` column: the gate results, plus the detail when the column holds it. */
internal data class DecodedFindingColumn(val gates: List<GateResult>, val detail: FindingDetail?)

/**
 * Encodes and decodes the `gates_evaluated` column of the `findings` table.
 *
 * The column holds a JSON object:
 * `{"gates":[{"gate","fired","explanation","evidence"}...],"detail":{...}}`. Each gate entry keeps
 * the `gate` and `fired` keys of the original list format, so a reader of gate results finds them
 * under the same names. The `detail` object holds the finding fields that have no column (see
 * [FindingDetail]).
 *
 * The decoder also reads the original format, a plain JSON list of gate entries. It never throws:
 * malformed text gives no gates and no detail, an unknown gate or a gate without an explanation
 * is skipped, and a detail with a missing or invalid field is dropped as a whole.
 */
internal object FindingCodec {
    private const val KEY_GATES = "gates"
    private const val KEY_DETAIL = "detail"
    private const val KEY_VERSION = "v"
    private const val VERSION = 1

    private const val KEY_GATE = "gate"
    private const val KEY_FIRED = "fired"
    private const val KEY_EXPLANATION = "explanation"
    private const val KEY_EVIDENCE = "evidence"

    private const val KEY_SIM = "sim"
    private const val KEY_TYPE = "type"
    private const val KEY_PHENOMENON = "phenomenon"
    private const val KEY_TAGS = "tags"
    private const val KEY_CLUSTER = "cluster"
    private const val KEY_RATE_BASED = "rate_based"
    private const val KEY_CONFIDENCE = "confidence"
    private const val KEY_SEQS = "evidence_seqs"
    private const val KEY_ARGS = "format_args"
    private const val KEY_SOURCE_SEQ = "source_seq"
    private const val KEY_SOURCE_SOURCE = "source_src"
    private const val KEY_SOURCE_BACKEND = "source_backend"

    private const val KEY_ARG_KIND = "k"
    private const val KEY_ARG_VALUE = "v"
    private const val ARG_COUNT = "count"
    private const val ARG_NUMBER = "number"
    private const val ARG_DECIMAL = "decimal"
    private const val ARG_DURATION = "duration"
    private const val ARG_NET = "net"
    private const val ARG_MASKED = "masked"
    private const val ARG_HASHED = "hashed"
    private const val ARG_TOKEN = "token"

    /** The column text for [finding]. */
    fun encode(finding: Finding): String {
        val gates = JSONArray()
        for (gate in finding.gatesEvaluated) {
            val evidence = JSONObject()
            for ((key, value) in gate.evidence.toSortedMap()) evidence.put(key, value)
            gates.put(
                JSONObject()
                    .put(KEY_GATE, gate.id.id)
                    .put(KEY_FIRED, gate.fired)
                    .put(KEY_EXPLANATION, gate.explanationKey)
                    .put(KEY_EVIDENCE, evidence),
            )
        }
        val detail = JSONObject()
            .put(KEY_VERSION, VERSION)
            .put(KEY_SIM, finding.sim.index)
            .put(KEY_TYPE, finding.incidentType.key)
            .put(KEY_PHENOMENON, finding.phenomenon)
            .put(KEY_TAGS, JSONArray().apply { finding.tags.forEach { put(it) } })
            .put(KEY_CLUSTER, finding.clusterKey)
            .put(KEY_RATE_BASED, finding.rateBased)
            .put(KEY_CONFIDENCE, finding.confidence.value)
            .put(KEY_SEQS, JSONArray().apply { finding.evidenceSeqs.forEach { put(it) } })
            .put(KEY_ARGS, JSONArray().apply { finding.formatArgs.forEach { put(encodeArg(it)) } })
        // Optional key: a finding without a source event writes none, so its text stays as before.
        finding.sourceEventSeq?.let { detail.put(KEY_SOURCE_SEQ, it) }
        finding.sourceEventSource?.let { detail.put(KEY_SOURCE_SOURCE, it) }
        finding.sourceEventBackend?.let { detail.put(KEY_SOURCE_BACKEND, it) }
        return JSONObject().put(KEY_GATES, gates).put(KEY_DETAIL, detail).toString()
    }

    /** Decodes the column [text]. Never throws. */
    fun decode(text: String): DecodedFindingColumn {
        val trimmed = text.trim()
        return try {
            when {
                trimmed.startsWith("[") -> DecodedFindingColumn(decodeGates(JSONArray(trimmed)), null)
                trimmed.startsWith("{") -> {
                    val root = JSONObject(trimmed)
                    val gates = root.optJSONArray(KEY_GATES)?.let(::decodeGates).orEmpty()
                    DecodedFindingColumn(gates, root.optJSONObject(KEY_DETAIL)?.let(::decodeDetail))
                }
                else -> EMPTY
            }
        } catch (_: JSONException) {
            EMPTY
        }
    }

    private val EMPTY = DecodedFindingColumn(emptyList(), null)

    private fun decodeGates(array: JSONArray): List<GateResult> {
        val result = ArrayList<GateResult>(array.length())
        val seen = HashSet<GateId>()
        for (i in 0 until array.length()) {
            val entry = array.optJSONObject(i) ?: continue
            val id = GateId.fromId(entry.optString(KEY_GATE)) ?: continue
            val explanation = entry.optString(KEY_EXPLANATION)
            if (explanation.isBlank() || !entry.has(KEY_FIRED) || !seen.add(id)) continue
            val fired = entry.opt(KEY_FIRED) as? Boolean ?: continue
            val evidence = LinkedHashMap<String, String>()
            entry.optJSONObject(KEY_EVIDENCE)?.let { map ->
                for (key in map.keys()) {
                    val value = map.opt(key) as? String ?: continue
                    evidence[key] = value
                }
            }
            result += GateResult(id = id, fired = fired, explanationKey = explanation, evidence = evidence)
        }
        return result
    }

    private fun decodeDetail(detail: JSONObject): FindingDetail? {
        if (detail.optInt(KEY_VERSION, -1) != VERSION) return null
        val simIndex = (detail.opt(KEY_SIM) as? Number)?.toInt() ?: return null
        if (simIndex < SimSlot.DEVICE.index) return null
        val type = IncidentType.fromKey(detail.optString(KEY_TYPE)) ?: return null
        val phenomenon = detail.optString(KEY_PHENOMENON)
        val cluster = detail.optString(KEY_CLUSTER)
        if (phenomenon.isBlank() || cluster.isBlank()) return null
        val rateBased = detail.opt(KEY_RATE_BASED) as? Boolean ?: return null
        val confidenceValue = (detail.opt(KEY_CONFIDENCE) as? Number)?.toInt() ?: return null
        val confidence = Confidence.fromValue(confidenceValue) ?: return null
        if (confidence == Confidence.CONFIDENCE_UNSPECIFIED) return null
        val tags = detail.optJSONArray(KEY_TAGS)?.let { array ->
            (0 until array.length()).map { array.opt(it) as? String ?: return null }
        } ?: return null
        val seqs = detail.optJSONArray(KEY_SEQS)?.let { array ->
            (0 until array.length()).map { index ->
                when (val value = array.opt(index)) {
                    is Long -> value
                    is Int -> value.toLong()
                    else -> return null
                }
            }
        } ?: return null
        if (seqs.isEmpty()) return null
        val args = detail.optJSONArray(KEY_ARGS)?.let { array ->
            (0 until array.length()).map { decodeArg(array.optJSONObject(it) ?: return null) ?: return null }
        } ?: return null
        // Optional: an older detail has no source event. A value that is not a whole number reads
        // as not known, so the finding still loads and merges by phenomenon only.
        val sourceSeq = when (val value = detail.opt(KEY_SOURCE_SEQ)) {
            is Long -> value
            is Int -> value.toLong()
            else -> null
        }
        // Optional too: an older detail has no source or backend, and reads as not known.
        val sourceSource = (detail.opt(KEY_SOURCE_SOURCE) as? Number)?.toInt()
        val sourceBackend = (detail.opt(KEY_SOURCE_BACKEND) as? String)
        return FindingDetail(
            sim = SimSlot(simIndex),
            incidentType = type,
            phenomenon = phenomenon,
            tags = tags,
            clusterKey = cluster,
            rateBased = rateBased,
            confidence = confidence,
            evidenceSeqs = seqs,
            formatArgs = args,
            sourceEventSeq = sourceSeq,
            sourceEventSource = sourceSource,
            sourceEventBackend = sourceBackend,
        )
    }

    private fun encodeArg(arg: FindingFormatArg): JSONObject {
        val (kind, value) = when (arg) {
            is FindingFormatArg.Count -> ARG_COUNT to arg.value
            is FindingFormatArg.Number -> ARG_NUMBER to arg.value
            is FindingFormatArg.Decimal -> ARG_DECIMAL to arg.value
            is FindingFormatArg.Duration -> ARG_DURATION to arg.millis
            is FindingFormatArg.NetworkType -> ARG_NET to arg.value.value
            is FindingFormatArg.Masked -> ARG_MASKED to arg.text
            is FindingFormatArg.Hashed -> ARG_HASHED to arg.hex
            is FindingFormatArg.Token -> ARG_TOKEN to arg.value
        }
        return JSONObject().put(KEY_ARG_KIND, kind).put(KEY_ARG_VALUE, value)
    }

    /** Decodes one argument. Null for an unknown kind, a wrong value type or a value out of range. */
    private fun decodeArg(entry: JSONObject): FindingFormatArg? {
        val value = entry.opt(KEY_ARG_VALUE) ?: return null
        return try {
            when (entry.optString(KEY_ARG_KIND)) {
                ARG_COUNT -> FindingFormatArg.Count(wholeNumber(value) ?: return null)
                ARG_NUMBER -> FindingFormatArg.Number(wholeNumber(value) ?: return null)
                ARG_DECIMAL -> FindingFormatArg.Decimal((value as? Number)?.toDouble() ?: return null)
                ARG_DURATION -> FindingFormatArg.Duration(wholeNumber(value) ?: return null)
                ARG_NET -> {
                    val code = wholeNumber(value)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE } ?: return null
                    FindingFormatArg.NetworkType(NetType.fromValue(code.toInt()) ?: return null)
                }
                ARG_MASKED -> FindingFormatArg.Masked(value as? String ?: return null)
                ARG_HASHED -> FindingFormatArg.Hashed(value as? String ?: return null)
                ARG_TOKEN -> FindingFormatArg.Token(value as? String ?: return null)
                else -> null
            }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun wholeNumber(value: Any): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        else -> null
    }
}
