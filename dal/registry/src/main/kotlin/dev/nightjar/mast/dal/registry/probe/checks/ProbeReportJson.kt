package dev.nightjar.mast.dal.registry.probe.checks

import dev.nightjar.mast.dal.api.model.QdbStatus
import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonNull
import dev.nightjar.mast.dal.registry.lint.JsonNumber
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParseException
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.JsonString
import dev.nightjar.mast.dal.registry.lint.JsonValue

/**
 * Writes and reads the stored probe report. The Health screen, the compatibility matrix and the
 * porting kit read the stored form, and the next probe compares against it.
 *
 * [encode] passes every text through [Evidence.clean] again, so the stored report never holds an
 * identifier even when a caller built the report by hand. [decode] is strict about types and
 * returns null for a document that it cannot trust, so a damaged file reads as "no previous
 * report" and never as a good result. A check that the document does not list reads as
 * [CheckStatus.UNKNOWN].
 */
object ProbeReportJson {
    /** The format version that [encode] writes and [decode] reads. */
    const val FORMAT: Int = 1

    private val parser = JsonParser()

    /** The JSON text of [report]. */
    fun encode(report: ProbeReport): String {
        val f = report.facts
        val checks = report.checks.joinToString(",", "[", "]") { c ->
            obj(
                "check" to str(c.check.key),
                "status" to str(c.status.key),
                "evidence" to str(Evidence.cleanOr(c.evidence, "")),
                "elapsedMs" to c.elapsedMs.toString(),
            )
        }
        // A name that breaks the probe name rule is left out, so the stored text never holds it.
        val radioApis = f.radioApis.entries
            .filter { Evidence.isValidApiName(it.key) }
            .joinToString(",", "{", "}") { (name, result) -> str(name) + ":" + str(result.key) }
        val facts = obj(
            "profileId" to strOrNull(f.profileId),
            "socManufacturer" to strOrNull(f.socManufacturer),
            "boardPlatform" to strOrNull(f.boardPlatform),
            "qrtrFound" to f.qrtrFound.joinToString(",", "[", "]"),
            "qrtrMissing" to f.qrtrMissing.joinToString(",", "[", "]"),
            "extBuildId" to strOrNull(f.extBuildId),
            "otaLogMode" to str(f.otaLogMode.key),
            "qdbStatus" to strOrNull(f.qdbStatus?.name?.lowercase()),
            "radioInterfaceVersion" to strOrNull(f.radioInterfaceVersion),
            "radioApis" to radioApis,
            "simSlots" to (f.simSlots?.toString() ?: "null"),
            "simPresent" to (f.simPresent?.toString() ?: "null"),
        )
        return obj(
            "format" to FORMAT.toString(),
            "startedAtMs" to report.startedAtMs.toString(),
            "durationMs" to report.durationMs.toString(),
            "checks" to checks,
            "facts" to facts,
            "limits" to report.limits.joinToString(",", "[", "]") { str(it.key) },
            "commandsSent" to report.commandsSent.joinToString(",", "[", "]") { str(Evidence.cleanOr(it, "other")) },
            "commandsDropped" to report.commandsDropped.toString(),
            "commandsRefused" to report.commandsRefused.toString(),
        )
    }

    /** The report in [text], or null when [text] is not a valid stored report of [FORMAT]. */
    fun decode(text: String): ProbeReport? {
        val parsed: JsonValue = try {
            parser.parse(text)
        } catch (e: JsonParseException) {
            return null
        }
        val root = parsed as? JsonObject ?: return null
        return try {
            decodeRoot(root)
        } catch (e: IllegalArgumentException) {
            // A wrong type, a missing field or a value out of range: the file is not trusted.
            null
        }
    }

    private fun decodeRoot(root: JsonObject): ProbeReport? {
        if (root.long("format") != FORMAT.toLong()) return null
        val byCheck = mutableMapOf<ProbeCheck, CheckResult>()
        for (item in root.array("checks")) {
            val o = item as? JsonObject ?: throw IllegalArgumentException("check is not an object")
            // A check or status from a newer format is skipped and then reads as unknown.
            val check = ProbeCheck.fromKey(o.string("check")) ?: continue
            val status = CheckStatus.fromKey(o.string("status")) ?: CheckStatus.UNKNOWN
            val evidence = Evidence.cleanOr(o.string("evidence"), "")
            val elapsed = o.long("elapsedMs")
            require(elapsed >= 0) { "elapsedMs is negative" }
            require(check !in byCheck) { "check listed twice" }
            byCheck[check] = CheckResult(check, status, evidence, elapsed)
        }
        val checks = ProbeCheck.entries.map { check ->
            byCheck[check] ?: CheckResult(check, CheckStatus.UNKNOWN, "not in the stored report", 0)
        }
        val f = root.obj("facts")
        val radioApis = mutableMapOf<String, ApiResult>()
        for ((name, value) in f.obj("radioApis").members) {
            val key = (value as? JsonString)?.value ?: throw IllegalArgumentException("API result is not a string")
            // The same name rule as the probe: a name that the probe would drop is dropped here.
            if (!Evidence.isValidApiName(name)) continue
            if (radioApis.size < ProbeFacts.MAX_RADIO_APIS) {
                radioApis[name] = ApiResult.fromKey(key) ?: ApiResult.UNKNOWN
            }
        }
        val facts = ProbeFacts(
            profileId = Evidence.clean(f.stringOrNull("profileId")),
            socManufacturer = Evidence.clean(f.stringOrNull("socManufacturer")),
            boardPlatform = Evidence.clean(f.stringOrNull("boardPlatform")),
            qrtrFound = f.longList("qrtrFound").take(ProbeFacts.MAX_QRTR_SERVICES),
            qrtrMissing = f.longList("qrtrMissing").take(ProbeFacts.MAX_QRTR_SERVICES),
            extBuildId = Evidence.clean(f.stringOrNull("extBuildId")),
            otaLogMode = OtaLogMode.fromKey(f.string("otaLogMode")) ?: OtaLogMode.UNKNOWN,
            qdbStatus = f.stringOrNull("qdbStatus")?.let { name ->
                QdbStatus.entries.firstOrNull { it.name.lowercase() == name }
            },
            radioInterfaceVersion = Evidence.clean(f.stringOrNull("radioInterfaceVersion")),
            radioApis = radioApis,
            simSlots = f.intOrNull("simSlots"),
            simPresent = f.intOrNull("simPresent"),
        )
        // The limits are derived again from the checks, so a stored list can never hide a limit.
        val stored = root.array("limits").mapNotNull { (it as? JsonString)?.value?.let(ProbeLimit::fromKey) }
        val limits = ProbeLimit.entries.filter { it in stored || it in ProbeLimit.from(checks) }
        val commands = root.array("commandsSent").mapNotNull { (it as? JsonString)?.value?.let(Evidence::clean) }
        return ProbeReport(
            startedAtMs = root.long("startedAtMs"),
            durationMs = root.long("durationMs"),
            checks = checks,
            facts = facts,
            limits = limits,
            commandsSent = commands.take(ProbeReport.MAX_COMMANDS),
            commandsDropped = root.int("commandsDropped"),
            commandsRefused = root.int("commandsRefused"),
        )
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

    private fun JsonObject.intOrNull(key: String): Int? = if (field(key) == JsonNull) null else int(key)

    private fun JsonObject.longList(key: String): List<Long> = array(key).map {
        val v = (it as? JsonNumber)?.asLong
            ?: throw IllegalArgumentException("$key holds a value that is not a whole number")
        require(v in 0..MAX_U32) { "$key holds a value out of range" }
        v
    }

    private fun obj(vararg members: Pair<String, String>): String =
        members.joinToString(",", "{", "}") { (k, v) -> str(k) + ":" + v }

    private fun strOrNull(value: String?): String = value?.let { str(Evidence.cleanOr(it, "")) } ?: "null"

    /** A JSON string literal for [value], with every character that JSON needs escaped. */
    internal fun str(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (c in value) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c.code < CONTROL_LIMIT -> out.append("\\u").append(c.code.toString(HEX).padStart(UNICODE_DIGITS, '0'))
                else -> out.append(c)
            }
        }
        out.append('"')
        return out.toString()
    }

    private const val MAX_U32: Long = 0xFFFF_FFFFL
    private const val CONTROL_LIMIT: Int = 0x20
    private const val HEX: Int = 16
    private const val UNICODE_DIGITS: Int = 4
}
