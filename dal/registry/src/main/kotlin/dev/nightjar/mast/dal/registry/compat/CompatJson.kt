package dev.nightjar.mast.dal.registry.compat

import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonBoolean
import dev.nightjar.mast.dal.registry.lint.JsonNull
import dev.nightjar.mast.dal.registry.lint.JsonNumber
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParseException
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.JsonString
import dev.nightjar.mast.dal.registry.lint.JsonValue

/**
 * One device row of the generated matrix.
 *
 * @property profileId The profile id.
 * @property probed True when a committed probe report backs the row.
 * @property cells Feature id to cell.
 */
data class CompatRow(val profileId: String, val probed: Boolean, val cells: Map<String, CompatCell>)

/** The generated matrix as the app bundles it. */
data class CompatMatrixFile(val features: List<String>, val rows: List<CompatRow>)

/**
 * The two JSON formats of the compatibility matrix.
 *
 * A probe report (`profiles/probe-reports/<profile>.json`), written by [writeReport] from the
 * registry matrix of a probed phone. It holds no identifier of the phone or SIM:
 * ```
 * {"schemaVersion": 1, "profile": "<id>",
 *  "features": {"<feature id>": {"value": "Needs L2"}, "<id>": {"value": "Not available", "reason": "needs_root"}}}
 * ```
 *
 * The generated matrix (`compat-matrix.json`), written by the `:profiles:compatMatrix` task and
 * bundled as the asset [ASSET_PATH], read by [readMatrix]:
 * ```
 * {"schemaVersion": 1, "features": ["<id>", ...],
 *  "devices": [{"profile": "<id>", "probed": true, "cells": {"<id>": {"value": "...", "reason": "...", "declared": false}}}]}
 * ```
 */
object CompatJson {
    const val SCHEMA_VERSION: Int = 1

    /** The asset path of the bundled matrix. */
    const val ASSET_PATH: String = "compat/compat-matrix.json"

    /** The largest matrix file read. */
    const val MAX_BYTES: Int = 4 * 1024 * 1024

    /** The most device rows and feature columns read. More are left out. */
    const val MAX_ROWS: Int = 512
    const val MAX_FEATURES: Int = 512

    private val ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")

    /**
     * The probe report text for [profileId]. Keys are sorted, so the same matrix gives the same
     * bytes. Throws [IllegalArgumentException] for an invalid profile id.
     */
    fun writeReport(profileId: String, cells: Map<String, CompatCell>): String {
        require(ID.matches(profileId)) { "Not a profile id." }
        val sb = StringBuilder()
        sb.append("{\n  \"schemaVersion\": ").append(SCHEMA_VERSION).append(",\n")
        sb.append("  \"profile\": ").append(quote(profileId)).append(",\n")
        sb.append("  \"features\": {")
        // A row of a broken descriptor can carry any text as its id. It is left out of the report.
        val sorted = cells.filterKeys { ID.matches(it) }.toSortedMap()
        sorted.entries.forEachIndexed { i, (id, cell) ->
            sb.append(if (i == 0) "\n" else ",\n")
            sb.append("    ").append(quote(id)).append(": {\"value\": ").append(quote(cell.value.label))
            if (cell.reason != null) sb.append(", \"reason\": ").append(quote(cell.reason))
            sb.append('}')
        }
        sb.append(if (sorted.isEmpty()) "}\n}\n" else "\n  }\n}\n")
        return sb.toString()
    }

    /** Reads a bundled matrix. Throws [IllegalArgumentException] with a reason for a bad file. */
    fun readMatrix(bytes: ByteArray): CompatMatrixFile {
        require(bytes.size <= MAX_BYTES) { "The matrix file is too large." }
        val root = try {
            JsonParser().parse(bytes)
        } catch (e: JsonParseException) {
            throw IllegalArgumentException("The matrix file is not valid JSON: ${e.reason}")
        }
        require(root is JsonObject) { "The matrix file is not a JSON object." }
        val version = (root.members["schemaVersion"] as? JsonNumber)?.text
        require(version == SCHEMA_VERSION.toString()) { "The matrix file has an unknown schema version." }
        val features = (root.members["features"] as? JsonArray)?.items.orEmpty()
            .mapNotNull { (it as? JsonString)?.value?.takeIf { v -> ID.matches(v) } }
            .distinct()
            .take(MAX_FEATURES)
        val devices =
            root.members["devices"] as? JsonArray
                ?: throw IllegalArgumentException("The matrix file has no device list.")
        val rows = devices.items.take(MAX_ROWS).mapNotNull { readRow(it, features.toSet()) }
        return CompatMatrixFile(features, rows)
    }

    private fun readRow(value: JsonValue, features: Set<String>): CompatRow? {
        val obj = value as? JsonObject ?: return null
        val profile = (obj.members["profile"] as? JsonString)?.value?.takeIf { ID.matches(it) } ?: return null
        val probed = (obj.members["probed"] as? JsonBoolean)?.value ?: false
        val cells = LinkedHashMap<String, CompatCell>()
        (obj.members["cells"] as? JsonObject)?.members?.forEach { (id, raw) ->
            if (id in features) readCell(raw)?.let { cells[id] = it }
        }
        return CompatRow(profile, probed, cells)
    }

    private fun readCell(value: JsonValue): CompatCell? {
        val obj = value as? JsonObject ?: return null
        val label = (obj.members["value"] as? JsonString)?.value ?: return null
        val cellValue = CompatValue.fromLabel(label) ?: return null
        val reason = when (val r = obj.members["reason"]) {
            null, JsonNull -> null
            is JsonString -> r.value
            else -> return null
        }
        val declared = (obj.members["declared"] as? JsonBoolean)?.value ?: false
        return try {
            CompatCell(cellValue, reason, declared)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** A JSON string literal. */
    fun quote(text: String): String {
        val sb = StringBuilder(text.length + 2).append('"')
        for (c in text) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append("\\u").append(String.format("%04x", c.code))
                else -> sb.append(c)
            }
        }
        return sb.append('"').toString()
    }
}
