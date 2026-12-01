package dev.nightjar.mast.dal.registry.probe.tier

import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonBoolean
import dev.nightjar.mast.dal.registry.lint.JsonLimits
import dev.nightjar.mast.dal.registry.lint.JsonNull
import dev.nightjar.mast.dal.registry.lint.JsonNumber
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParseException
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.JsonString
import dev.nightjar.mast.dal.registry.lint.JsonValue
import dev.nightjar.mast.dal.registry.probe.checks.Evidence
import dev.nightjar.mast.dal.registry.probe.checks.ProbeReport
import dev.nightjar.mast.dal.registry.probe.checks.ProbeReportJson

/**
 * One stored probe result: the report, the tier, the trigger values, why the probe ran and the
 * diff against the previous record. Health, the compatibility matrix and the porting kit read it.
 *
 * @property report The probe report. It holds no identifier.
 * @property tier The tier and its rule.
 * @property trigger The values that the next start compares to decide on a new probe.
 * @property reasons Why this probe ran, in enum order. Never empty.
 * @property diff The differences against the previous record.
 */
data class ProbeRecord(
    val report: ProbeReport,
    val tier: TierDecision,
    val trigger: ProbeTriggerState,
    val reasons: List<ReprobeReason>,
    val diff: ProbeDiff,
) {
    init {
        require(reasons.isNotEmpty()) { "A record says why the probe ran" }
        require(reasons.distinct() == reasons) { "Reasons must be unique" }
    }
}

/**
 * Writes and reads the stored [ProbeRecord]. The report part uses [ProbeReportJson].
 * [decode] returns null for any document that it cannot trust, so a damaged file reads as "no
 * previous record" and the next start probes again.
 */
object ProbeRecordJson {
    /** The format version that [encode] writes and [decode] reads. */
    const val FORMAT: Int = 1

    /** The largest stored record. */
    private const val MAX_BYTES: Int = 512 * 1024

    private val parser = JsonParser(JsonLimits(maxBytes = MAX_BYTES, maxStringChars = MAX_BYTES))

    /** The JSON text of [record]. */
    fun encode(record: ProbeRecord): String {
        val t = record.trigger
        val trigger = obj(
            "fingerprintSha256" to strOrNull(t.fingerprintSha256),
            "extBuildIdSha256" to strOrNull(t.extBuildIdSha256),
            "apiLevel" to t.apiLevel.toString(),
        )
        val entries = record.diff.entries.joinToString(",", "[", "]") { e ->
            obj(
                "kind" to str(e.kind.key),
                "item" to str(Evidence.cleanOr(e.item, "")),
                "from" to strOrNull(e.from?.let { Evidence.cleanOr(it, "") }),
                "to" to strOrNull(e.to?.let { Evidence.cleanOr(it, "") }),
            )
        }
        val diff = obj(
            "hasPrevious" to record.diff.hasPrevious.toString(),
            "droppedCount" to record.diff.droppedCount.toString(),
            "entries" to entries,
        )
        return obj(
            "format" to FORMAT.toString(),
            "tierRule" to str(record.tier.rule.key),
            "trigger" to trigger,
            "reasons" to record.reasons.joinToString(",", "[", "]") { str(it.key) },
            "diff" to diff,
            "report" to str(ProbeReportJson.encode(record.report)),
        )
    }

    /** The record in [text], or null when [text] is not a valid stored record of [FORMAT]. */
    fun decode(text: String): ProbeRecord? {
        val parsed: JsonValue = try {
            parser.parse(text)
        } catch (e: JsonParseException) {
            return null
        }
        val root = parsed as? JsonObject ?: return null
        return try {
            decodeRoot(root)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun decodeRoot(root: JsonObject): ProbeRecord? {
        if (root.long("format") != FORMAT.toLong()) return null
        val rule = TierRule.fromKey(root.string("tierRule")) ?: return null
        val report = ProbeReportJson.decode(root.string("report")) ?: return null
        val t = root.obj("trigger")
        val trigger = ProbeTriggerState(
            fingerprintSha256 = t.stringOrNull("fingerprintSha256"),
            extBuildIdSha256 = t.stringOrNull("extBuildIdSha256"),
            apiLevel = t.int("apiLevel"),
        )
        val reasonKeys = root.array("reasons").map {
            (it as? JsonString)?.value ?: throw IllegalArgumentException("reason is not a string")
        }
        // An unknown reason from a newer format is skipped. A record keeps at least one reason.
        val reasons = ReprobeReason.entries.filter { r -> reasonKeys.any { it == r.key } }
        if (reasons.isEmpty()) return null
        val d = root.obj("diff")
        val entries = d.array("entries").map { item ->
            val e = item as? JsonObject ?: throw IllegalArgumentException("diff entry is not an object")
            DiffEntry(
                kind = DiffKind.fromKey(e.string("kind")) ?: throw IllegalArgumentException("unknown diff kind"),
                item = Evidence.cleanOr(e.string("item"), ""),
                from = e.stringOrNull("from")?.let { Evidence.cleanOr(it, "") },
                to = e.stringOrNull("to")?.let { Evidence.cleanOr(it, "") },
            )
        }
        val hasPrevious = (d.field("hasPrevious") as? JsonBoolean)?.value
            ?: throw IllegalArgumentException("hasPrevious is not a boolean")
        val diff = ProbeDiff(hasPrevious, entries, d.int("droppedCount"))
        return ProbeRecord(report, TierDecision(rule), trigger, reasons, diff)
    }

    private fun JsonObject.field(key: String): JsonValue =
        this[key] ?: throw IllegalArgumentException("missing field $key")

    private fun JsonObject.obj(key: String): JsonObject =
        field(key) as? JsonObject ?: throw IllegalArgumentException("$key is not an object")

    private fun JsonObject.array(key: String): List<JsonValue> =
        (field(key) as? JsonArray)?.items ?: throw IllegalArgumentException("$key is not an array")

    private fun JsonObject.string(key: String): String =
        (field(key) as? JsonString)?.value ?: throw IllegalArgumentException("$key is not a string")

    private fun JsonObject.stringOrNull(key: String): String? = when (val v = field(key)) {
        JsonNull -> null
        is JsonString -> v.value
        else -> throw IllegalArgumentException("$key is not a string or null")
    }

    private fun JsonObject.long(key: String): Long =
        (field(key) as? JsonNumber)?.asLong ?: throw IllegalArgumentException("$key is not a whole number")

    private fun JsonObject.int(key: String): Int {
        val v = long(key)
        require(v in 0..Int.MAX_VALUE) { "$key is out of range" }
        return v.toInt()
    }

    private fun obj(vararg members: Pair<String, String>): String =
        members.joinToString(",", "{", "}") { (k, v) -> str(k) + ":" + v }

    private fun str(value: String): String = ProbeReportJson.str(value)

    private fun strOrNull(value: String?): String = value?.let(::str) ?: "null"
}
