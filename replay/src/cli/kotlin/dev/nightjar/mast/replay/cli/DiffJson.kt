package dev.nightjar.mast.replay.cli

import dev.nightjar.mast.replay.report.ReportDiffResult
import dev.nightjar.mast.replay.report.ReportIncident
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** The JSON form of a report diff (`diff.json`), for people and for CI logs. It is written only. */
object DiffJson {
    /** The format version in the file. */
    const val FORMAT: Int = 1

    private val pretty = Json { prettyPrint = true }

    /** The JSON text of [diff]. */
    fun encode(diff: ReportDiffResult): String = pretty.encodeToString(JsonElement.serializer(), toJson(diff))

    private fun toJson(diff: ReportDiffResult): JsonObject = buildJsonObject {
        put("format", FORMAT)
        put("same", diff.same)
        putJsonArray("onlyA") { diff.onlyA.forEach { add(incident(it)) } }
        putJsonArray("onlyB") { diff.onlyB.forEach { add(incident(it)) } }
        putJsonArray("changed") {
            diff.changed.forEach { change ->
                add(
                    buildJsonObject {
                        put("a", incident(change.a))
                        put("b", incident(change.b))
                        putJsonArray("changes") { change.changes.forEach { add(JsonPrimitive(it)) } }
                    },
                )
            }
        }
        putJsonArray("analyzers") {
            diff.analyzers.forEach { delta ->
                add(
                    buildJsonObject {
                        put("id", delta.id)
                        put("versionA", delta.versionA)
                        put("versionB", delta.versionB)
                        put("findingsA", delta.findingsA)
                        put("findingsB", delta.findingsB)
                    },
                )
            }
        }
    }

    /** One incident, with the same keys as in the report. */
    internal fun incident(i: ReportIncident): JsonObject = buildJsonObject {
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
}
