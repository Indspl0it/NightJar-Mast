package dev.nightjar.mast.replay.report

import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * One incident that a fixture must give.
 *
 * @property sim the SIM slot, or -1 for the device.
 * @property type the incident type key.
 * @property verdict the verdict key.
 * @property gatesFired the gate IDs that must have changed the verdict. The set must match exactly.
 */
data class ExpectedIncident(val sim: Int, val type: String, val verdict: String, val gatesFired: Set<String>)

/**
 * The expected file of one fixture (`expected.json`).
 *
 * @property incidents the incidents the replay must give, no more and no fewer.
 * @property maxWorthALookPerWeekPerSim the most Suspicious incidents of one SIM in any 7 days, or
 *   null for no limit.
 * @property maxLikelyAttack the most Threat incidents in the replay, or null for no limit.
 */
data class ExpectedFile(
    val incidents: List<ExpectedIncident>,
    val maxWorthALookPerWeekPerSim: Int?,
    val maxLikelyAttack: Int?,
)

/** An expected file that cannot be read. The message says what is wrong. */
class ExpectedFileException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The score of a report against an expected file.
 *
 * @property truePositives expected incidents that the replay gave.
 * @property falsePositives incidents of Suspicious or higher that no expected incident names.
 * @property falseNegatives expected incidents that the replay did not give.
 * @property precision true positives over true and false positives, or null when both are zero.
 * @property recall true positives over true positives and false negatives, or null when both are zero.
 * @property falsePositivesPerDay per SIM slot: its false positives per replayed day, or null when the
 *   replayed time is not known.
 * @property missing the expected incidents that the replay did not give.
 * @property unexpected every incident that no expected incident names, info incidents included.
 * @property limitViolations each limit of the expected file that the report breaks, in plain words.
 * @property passed true when the report gives exactly the expected incidents and breaks no limit.
 */
data class ReportScore(
    val truePositives: Int,
    val falsePositives: Int,
    val falseNegatives: Int,
    val precision: Double?,
    val recall: Double?,
    val falsePositivesPerDay: Map<Int, Double?>,
    val missing: List<ExpectedIncident>,
    val unexpected: List<ReportIncident>,
    val limitViolations: List<String>,
    val passed: Boolean,
)

/** Reads expected files and scores reports against them. */
object ExpectedScoring {
    /** The largest expected file, in characters. */
    const val MAX_TEXT_CHARS: Int = 4 * 1024 * 1024

    /** The most incidents in one expected file. */
    const val MAX_INCIDENTS: Int = 10_000

    /** The window of the Suspicious limit. */
    const val WEEK_MS: Long = 7L * 24 * 60 * 60 * 1000

    private val json = Json { ignoreUnknownKeys = true }

    /** Parses an expected file. Throws [ExpectedFileException] with the reason when it is not valid. */
    fun parse(text: String): ExpectedFile {
        if (text.length > MAX_TEXT_CHARS) throw ExpectedFileException("The expected file is larger than $MAX_TEXT_CHARS characters.")
        val element = try {
            json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw ExpectedFileException("The expected file is not valid JSON.", e)
        } catch (e: IllegalArgumentException) {
            throw ExpectedFileException("The expected file is not valid JSON.", e)
        }
        val root = element as? JsonObject ?: throw ExpectedFileException("The expected file must be one JSON object.")
        val list = when (val incidents = root["incidents"]) {
            null, JsonNull -> emptyList()
            is JsonArray -> incidents
            else -> throw ExpectedFileException("\"incidents\" must be a list.")
        }
        if (list.size > MAX_INCIDENTS) throw ExpectedFileException("The expected file lists more than $MAX_INCIDENTS incidents.")
        return ExpectedFile(
            incidents = list.mapIndexed { index, element -> incidentOf(index, element) },
            maxWorthALookPerWeekPerSim = limitOf(root, "maxWorthALookPerWeekPerSim"),
            maxLikelyAttack = limitOf(root, "maxLikelyAttack"),
        )
    }

    /**
     * Scores [report] against [expected]. Each expected incident matches at most one incident of the
     * report, with a SIM of the incident, the same type and verdict, and exactly the same gates.
     * Earlier incidents match first.
     */
    fun score(report: ReplayReport, expected: ExpectedFile): ReportScore {
        val free = report.incidents.toMutableList()
        val missing = ArrayList<ExpectedIncident>()
        var matched = 0
        for (want in expected.incidents) {
            val index = free.indexOfFirst { matches(it, want) }
            if (index < 0) {
                missing += want
            } else {
                free.removeAt(index)
                matched++
            }
        }
        val falsePositives = free.filter { it.verdict != ReportKeys.INFO }
        val violations = limitViolations(report, expected)
        val days = report.days
        val sims = (report.incidents.flatMap { it.sims } + expected.incidents.map { it.sim }).toSortedSet()
        val perDay = sims.associateWith { sim ->
            days?.let { d -> falsePositives.count { sim in it.sims } / d }
        }
        return ReportScore(
            truePositives = matched,
            falsePositives = falsePositives.size,
            falseNegatives = missing.size,
            precision = ratio(matched, matched + falsePositives.size),
            recall = ratio(matched, matched + missing.size),
            falsePositivesPerDay = perDay,
            missing = missing,
            unexpected = free,
            limitViolations = violations,
            passed = missing.isEmpty() && free.isEmpty() && violations.isEmpty(),
        )
    }

    /** [report] with its score against [expected]. */
    fun scored(report: ReplayReport, expected: ExpectedFile): ReplayReport = report.copy(score = score(report, expected))

    private fun matches(actual: ReportIncident, want: ExpectedIncident): Boolean =
        want.sim in actual.sims && actual.type == want.type && actual.verdict == want.verdict &&
            actual.gates.toSet() == want.gatesFired

    private fun limitViolations(report: ReplayReport, expected: ExpectedFile): List<String> {
        val out = ArrayList<String>()
        expected.maxLikelyAttack?.let { max ->
            val count = report.incidents.count { it.verdict == ReportKeys.LIKELY_ATTACK }
            if (count > max) out += "The replay has $count Threat incidents. The limit is $max."
        }
        expected.maxWorthALookPerWeekPerSim?.let { max ->
            val bySim = report.incidents
                .filter { it.verdict == ReportKeys.WORTH_A_LOOK }
                .flatMap { incident -> incident.sims.map { it to incident.range.startMs } }
                .groupBy({ it.first }, { it.second })
            for ((sim, starts) in bySim.toSortedMap()) {
                val most = mostInWindow(starts.sorted(), WEEK_MS)
                if (most > max) out += "SIM slot $sim has $most Suspicious incidents in 7 days. The limit is $max."
            }
        }
        return out
    }

    /** The most values of [sorted] inside one window of [windowMs] (start included, end excluded). */
    internal fun mostInWindow(sorted: List<Long>, windowMs: Long): Int {
        var most = 0
        var from = 0
        for (to in sorted.indices) {
            while (sorted[to] - sorted[from] >= windowMs) from++
            most = maxOf(most, to - from + 1)
        }
        return most
    }

    private fun ratio(part: Int, whole: Int): Double? = if (whole == 0) null else part.toDouble() / whole

    private fun incidentOf(index: Int, element: JsonElement): ExpectedIncident {
        val where = "Expected incident ${index + 1}"
        val obj = element as? JsonObject ?: throw ExpectedFileException("$where must be an object.")
        val sim = (obj["sim"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?: throw ExpectedFileException("$where needs \"sim\" as a whole number.")
        if (sim < -1) throw ExpectedFileException("$where has a SIM slot below -1.")
        val type = stringOf(obj, "type") ?: throw ExpectedFileException("$where needs \"type\".")
        if (IncidentType.fromKey(type) == null) throw ExpectedFileException("$where has an unknown type: $type")
        val verdict = stringOf(obj, "verdict") ?: throw ExpectedFileException("$where needs \"verdict\".")
        if (ReportKeys.verdictOf(verdict) == null) throw ExpectedFileException("$where has an unknown verdict: $verdict")
        val gates = when (val raw = obj["gatesFired"]) {
            null, JsonNull -> emptySet()
            is JsonArray -> raw.mapTo(LinkedHashSet()) { gate ->
                val id = (gate as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw ExpectedFileException("$where has a gate that is not a text.")
                if (GateId.entries.none { it.id == id }) throw ExpectedFileException("$where has an unknown gate: $id")
                id
            }
            else -> throw ExpectedFileException("$where needs \"gatesFired\" as a list.")
        }
        return ExpectedIncident(sim, type, verdict, gates)
    }

    private fun stringOf(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun limitOf(root: JsonObject, key: String): Int? {
        val raw = root[key] ?: return null
        if (raw == JsonNull) return null
        val value = (raw as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?: throw ExpectedFileException("\"$key\" must be a whole number.")
        if (value < 0) throw ExpectedFileException("\"$key\" must be 0 or more.")
        return value
    }
}
