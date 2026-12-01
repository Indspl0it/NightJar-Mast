package dev.nightjar.mast.replay.report

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** A report text that cannot be read. The message says what is wrong. */
class ReportFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The JSON form of [ReplayReport] (`report.json`). [encode] then [decode] gives the same report.
 * The keys follow the report model. Doubles that are not finite are written as null.
 */
object ReportJson {
    /** The format version in the file. A file of another version is refused. */
    const val FORMAT: Int = 1

    /** The largest report text that [decode] reads, in characters. */
    const val MAX_TEXT_CHARS: Int = 64 * 1024 * 1024

    private val pretty = Json { prettyPrint = true }
    private val reader = Json { ignoreUnknownKeys = true }

    /** The JSON text of [report]. */
    fun encode(report: ReplayReport): String = pretty.encodeToString(JsonElement.serializer(), toJson(report))

    /** Reads a report text. Throws [ReportFormatException] when it is not a valid report. */
    fun decode(text: String): ReplayReport {
        if (text.length > MAX_TEXT_CHARS) throw ReportFormatException("The report is larger than $MAX_TEXT_CHARS characters.")
        val element = try {
            reader.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw ReportFormatException("The report is not valid JSON.", e)
        } catch (e: IllegalArgumentException) {
            throw ReportFormatException("The report is not valid JSON.", e)
        }
        val root = element as? JsonObject ?: throw ReportFormatException("The report must be one JSON object.")
        val format = int(root, "format")
        if (format != FORMAT) throw ReportFormatException("The report format $format is not $FORMAT.")
        return ReplayReport(
            incidents = array(root, "incidents").map { incidentOf(it) },
            analyzers = array(root, "analyzers").map { analyzerOf(it) },
            eventsReplayed = long(root, "eventsReplayed"),
            firstNs = longOrNull(root, "firstNs"),
            lastNs = longOrNull(root, "lastNs"),
            problems = array(root, "problems").map { textOf(it, "problems") },
            score = (root["score"] as? JsonObject)?.let { scoreOf(it) },
        )
    }

    private fun toJson(report: ReplayReport): JsonObject = buildJsonObject {
        put("format", FORMAT)
        put("eventsReplayed", report.eventsReplayed)
        put("firstNs", report.firstNs)
        put("lastNs", report.lastNs)
        putJsonArray("incidents") { report.incidents.forEach { add(incidentJson(it)) } }
        putJsonArray("analyzers") {
            report.analyzers.forEach { a ->
                add(
                    buildJsonObject {
                        put("id", a.id)
                        put("version", a.version)
                        put("source", a.source)
                        put("findings", a.findings)
                    },
                )
            }
        }
        putJsonArray("problems") { report.problems.forEach { add(JsonPrimitive(it)) } }
        report.score?.let { put("score", scoreJson(it)) }
    }

    private fun incidentJson(i: ReportIncident): JsonObject = buildJsonObject {
        putJsonArray("sims") { i.sims.forEach { add(JsonPrimitive(it)) } }
        put("cluster", i.cluster)
        put("type", i.type)
        put("verdict", i.verdict)
        putJsonArray("gates") { i.gates.forEach { add(JsonPrimitive(it)) } }
        putJsonArray("signals") { i.signals.forEach { add(JsonPrimitive(it)) } }
        put("count", i.count)
        put(
            "range",
            buildJsonObject {
                put("startMs", i.range.startMs)
                put("endMs", i.range.endMs)
                put("startNs", i.range.startNs)
                put("endNs", i.range.endNs)
            },
        )
    }

    private fun scoreJson(s: ReportScore): JsonObject = buildJsonObject {
        put("truePositives", s.truePositives)
        put("falsePositives", s.falsePositives)
        put("falseNegatives", s.falseNegatives)
        put("precision", finite(s.precision))
        put("recall", finite(s.recall))
        put(
            "falsePositivesPerDay",
            buildJsonObject { s.falsePositivesPerDay.forEach { (sim, rate) -> put(sim.toString(), finite(rate)) } },
        )
        putJsonArray("missing") {
            s.missing.forEach { m ->
                add(
                    buildJsonObject {
                        put("sim", m.sim)
                        put("type", m.type)
                        put("verdict", m.verdict)
                        putJsonArray("gatesFired") { m.gatesFired.sorted().forEach { add(JsonPrimitive(it)) } }
                    },
                )
            }
        }
        putJsonArray("unexpected") { s.unexpected.forEach { add(incidentJson(it)) } }
        putJsonArray("limitViolations") { s.limitViolations.forEach { add(JsonPrimitive(it)) } }
        put("passed", s.passed)
    }

    private fun finite(value: Double?): Double? = value?.takeIf { it.isFinite() }

    private fun incidentOf(e: JsonElement): ReportIncident {
        val o = e as? JsonObject ?: throw ReportFormatException("An incident is not an object.")
        val r = o["range"] as? JsonObject ?: throw ReportFormatException("An incident has no range.")
        return ReportIncident(
            sims = array(o, "sims").map { intOf(it, "sims") },
            cluster = text(o, "cluster"),
            type = text(o, "type"),
            verdict = text(o, "verdict"),
            gates = array(o, "gates").map { textOf(it, "gates") },
            signals = array(o, "signals").map { textOf(it, "signals") },
            count = int(o, "count"),
            range = ReportRange(long(r, "startMs"), long(r, "endMs"), long(r, "startNs"), long(r, "endNs")),
        )
    }

    private fun analyzerOf(e: JsonElement): ReportAnalyzer {
        val o = e as? JsonObject ?: throw ReportFormatException("An analyzer is not an object.")
        return ReportAnalyzer(text(o, "id"), int(o, "version"), text(o, "source"), long(o, "findings"))
    }

    private fun scoreOf(o: JsonObject): ReportScore {
        val perDay = (o["falsePositivesPerDay"] as? JsonObject).orEmpty().entries.associate { (key, value) ->
            val sim = key.toIntOrNull() ?: throw ReportFormatException("A SIM slot key is not a number: $key")
            sim to (value as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
        }
        return ReportScore(
            truePositives = int(o, "truePositives"),
            falsePositives = int(o, "falsePositives"),
            falseNegatives = int(o, "falseNegatives"),
            precision = doubleOrNull(o, "precision"),
            recall = doubleOrNull(o, "recall"),
            falsePositivesPerDay = perDay,
            missing = array(o, "missing").map { m ->
                val mo = m as? JsonObject ?: throw ReportFormatException("A missing incident is not an object.")
                ExpectedIncident(int(mo, "sim"), text(mo, "type"), text(mo, "verdict"), array(mo, "gatesFired").mapTo(LinkedHashSet()) { textOf(it, "gatesFired") })
            },
            unexpected = array(o, "unexpected").map { incidentOf(it) },
            limitViolations = array(o, "limitViolations").map { textOf(it, "limitViolations") },
            passed = (o["passed"] as? JsonPrimitive)?.content == "true",
        )
    }

    private fun array(o: JsonObject, key: String): JsonArray = when (val v = o[key]) {
        null, JsonNull -> JsonArray(emptyList())
        is JsonArray -> v
        else -> throw ReportFormatException("\"$key\" must be a list.")
    }

    private fun number(o: JsonObject, key: String): JsonPrimitive? =
        (o[key] as? JsonPrimitive)?.takeIf { !it.isString && it != JsonNull }

    private fun long(o: JsonObject, key: String): Long =
        number(o, key)?.longOrNull ?: throw ReportFormatException("\"$key\" must be a whole number.")

    private fun longOrNull(o: JsonObject, key: String): Long? {
        if (o[key] == null || o[key] == JsonNull) return null
        return long(o, key)
    }

    private fun int(o: JsonObject, key: String): Int =
        number(o, key)?.intOrNull ?: throw ReportFormatException("\"$key\" must be a whole number.")

    private fun doubleOrNull(o: JsonObject, key: String): Double? = number(o, key)?.doubleOrNull

    private fun text(o: JsonObject, key: String): String =
        textOrNull(o, key) ?: throw ReportFormatException("\"$key\" must be a text.")

    private fun textOrNull(o: JsonObject, key: String): String? =
        (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun textOf(e: JsonElement, key: String): String =
        (e as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw ReportFormatException("\"$key\" holds a value that is not a text.")

    private fun intOf(e: JsonElement, key: String): Int =
        (e as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: throw ReportFormatException("\"$key\" holds a value that is not a whole number.")
}
