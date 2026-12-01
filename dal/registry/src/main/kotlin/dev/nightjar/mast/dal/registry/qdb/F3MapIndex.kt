package dev.nightjar.mast.dal.registry.qdb

import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonNumber
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParseException
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.JsonString
import dev.nightjar.mast.dal.registry.lint.LintSource
import dev.nightjar.mast.dal.registry.profile.ProfileLoadReport

/**
 * The qdb match block of one accepted F3 map.
 *
 * @property mapId The map id (`map`).
 * @property version The map revision.
 * @property buildPrefix The modem build ID prefix that the map is for (`qdb_match.build_prefix`).
 * @property qdbSha256 The qdb digests that the map was written against (`qdb_match.qdb_sha256`).
 */
data class F3MapMatch(val mapId: String, val version: Int, val buildPrefix: String, val qdbSha256: Set<String>)

/** Reads the qdb match blocks of the F3 maps that the loader accepted. */
object F3MapIndex {

    private val SHA256 = Regex("[0-9a-f]{64}")

    /** The match blocks of the accepted maps of [report]. A map whose block cannot be read is left out. */
    fun from(report: ProfileLoadReport): List<F3MapMatch> = report.lintMaps.mapNotNull { parse(it) }

    /**
     * The match block of one map file, or null when the file has no usable block. The loader has
     * already checked the map, so null means a damaged file and the map is not used.
     */
    fun parse(source: LintSource): F3MapMatch? {
        val root = try {
            JsonParser().parse(source.bytes) as? JsonObject
        } catch (e: JsonParseException) {
            null
        } ?: return null
        val id = (root.members["map"] as? JsonString)?.value?.takeIf { it.isNotBlank() } ?: return null
        val version = (root.members["version"] as? JsonNumber)?.text?.toIntOrNull() ?: return null
        val match = root.members["qdb_match"] as? JsonObject ?: return null
        val prefix = (match.members["build_prefix"] as? JsonString)?.value?.takeIf { it.isNotBlank() } ?: return null
        val list = match.members["qdb_sha256"] as? JsonArray ?: return null
        val digests = list.items.mapNotNull { (it as? JsonString)?.value?.takeIf { v -> SHA256.matches(v) } }.toSet()
        if (digests.isEmpty()) return null
        return F3MapMatch(id, version, prefix, digests)
    }
}
