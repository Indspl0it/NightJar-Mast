package dev.nightjar.mast.policy.model

import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** The result of reading one preset file. */
sealed interface PresetParseResult {
    data class Ok(val preset: Preset) : PresetParseResult

    /** The file is not a valid preset. [reason] names the first problem. */
    data class Invalid(val reason: String) : PresetParseResult
}

/**
 * Reads the preset files (`assets/presets/<level>.json`, format `schema.json` next to them). It
 * checks the same rules as the schema and never throws: a bad file gives [PresetParseResult.Invalid].
 * A preset that cannot be read is never replaced by a guess; the caller keeps the policy at the
 * last good presets or reports the error.
 */
object PresetParser {
    const val SCHEMA_VERSION: Int = 1
    private const val MAX_ENTRIES = 256

    private val ENTRY_FIELDS =
        setOf("key", "value", "capabilities", "minInstallLevel", "shield", "conditions", "conditionMatch", "whenUnmet")

    fun parse(text: String): PresetParseResult {
        val element = when (val read = PresetJson.parse(text)) {
            is JsonReadResult.Ok -> read.element
            is JsonReadResult.TooLarge -> return invalid("the file is larger than ${PresetJson.MAX_CHARS} characters")
            is JsonReadResult.Malformed -> return invalid("not valid JSON: ${read.message}")
        }
        val root = element as? JsonObject ?: return invalid("not a JSON object")
        if (root.keys != setOf("schemaVersion", "level", "entries")) return invalid("unexpected top-level fields")
        if (number(root["schemaVersion"]) != SCHEMA_VERSION.toString()) return invalid("schema version is not $SCHEMA_VERSION")
        val level = string(root["level"])?.let(Level::fromKey) ?: return invalid("unknown level")
        val items = root["entries"] as? JsonArray ?: return invalid("entries is not a list")
        if (items.isEmpty() || items.size > MAX_ENTRIES) return invalid("entries must hold 1 to $MAX_ENTRIES items")
        val entries = ArrayList<PresetEntry>(items.size)
        for ((index, item) in items.withIndex()) {
            when (val e = entry(item)) {
                is EntryResult.Ok -> entries.add(e.entry)
                is EntryResult.Bad -> return invalid("entry $index: ${e.reason}")
            }
        }
        if (entries.map { it.key }.toSet().size != entries.size) return invalid("two entries have the same key")
        return PresetParseResult.Ok(Preset(level, entries))
    }

    /** Reads the three preset files into one set, or gives the first problem. */
    fun parseSet(watch: String, guard: String, lockdown: String): PresetSetResult {
        val presets = listOf(Level.WATCH to watch, Level.GUARD to guard, Level.LOCKDOWN to lockdown).map { (level, text) ->
            when (val r = parse(text)) {
                is PresetParseResult.Invalid -> return PresetSetResult.Invalid("${level.key}: ${r.reason}")
                is PresetParseResult.Ok -> {
                    if (r.preset.level != level) return PresetSetResult.Invalid("${level.key}: the file is for ${r.preset.level.key}")
                    r.preset
                }
            }
        }
        val (w, g, l) = presets
        if (w.keys != g.keys || g.keys != l.keys) return PresetSetResult.Invalid("the presets name different features")
        return PresetSetResult.Ok(PresetSet(w, g, l))
    }

    private sealed interface EntryResult {
        data class Ok(val entry: PresetEntry) : EntryResult
        data class Bad(val reason: String) : EntryResult
    }

    private fun entry(node: JsonElement): EntryResult {
        val m = node as? JsonObject ?: return bad("not an object")
        if (!ENTRY_FIELDS.containsAll(m.keys)) return bad("unexpected field")
        val key = string(m["key"])?.takeIf { PresetEntry.FEATURE_KEY.matches(it) } ?: return bad("bad key")
        val value = m["value"]?.let(::featureValue) ?: return bad("$key: bad value")
        val caps = m["capabilities"] as? JsonArray ?: return bad("$key: capabilities is not a list")
        val capabilities = LinkedHashSet<CapabilityId>()
        for (c in caps) {
            val id = string(c)?.let(::capabilityId) ?: return bad("$key: bad capability ID")
            if (!capabilities.add(id)) return bad("$key: a capability appears twice")
        }
        val install = string(m["minInstallLevel"])
            ?.let { v -> InstallLevel.entries.firstOrNull { it.name == v } }
            ?: return bad("$key: bad install level")
        val shield = when (val s = m["shield"]) {
            null -> false
            else -> bool(s) ?: return bad("$key: shield is not true or false")
        }
        val condItems = m["conditions"] as? JsonArray ?: return bad("$key: conditions is not a list")
        val conditions = ArrayList<PresetCondition>()
        for (c in condItems) {
            val cond = condition(c) ?: return bad("$key: bad condition")
            if (cond in conditions) return bad("$key: a condition appears twice")
            conditions.add(cond)
        }
        val matchNode = m["conditionMatch"]
        val unmetNode = m["whenUnmet"]
        if (conditions.isEmpty()) {
            if (matchNode != null || unmetNode != null) return bad("$key: a plain cell has a condition match or an unmet value")
            return EntryResult.Ok(PresetEntry(key, value, capabilities, install, shield))
        }
        val match = string(matchNode)?.let(ConditionMatch::fromKey)
            ?: return bad("$key: a conditional cell needs conditionMatch")
        val unmet = unmetNode?.let(::featureValue) ?: return bad("$key: a conditional cell needs whenUnmet")
        return EntryResult.Ok(PresetEntry(key, value, capabilities, install, shield, conditions, match, unmet))
    }

    private fun featureValue(node: JsonElement): FeatureValue? {
        val m = node as? JsonObject ?: return null
        val kind = string(m["kind"]) ?: return null
        fun only(vararg fields: String) = m.keys == setOf("kind", *fields)
        return when (kind) {
            "on" -> FeatureValue.On.takeIf { only() }
            "off" -> FeatureValue.Off.takeIf { only() }
            "suggest" -> FeatureValue.Suggest.takeIf { only() }
            "auto" -> if (!only("trigger")) {
                null
            } else {
                string(m["trigger"])?.let(AutoTrigger::fromKey)?.let { FeatureValue.Auto(it) }
            }
            "mode" -> if (!only("mode")) {
                null
            } else {
                string(m["mode"])?.takeIf { FeatureValue.NAME.matches(it) }?.let { FeatureValue.Mode(it) }
            }
            "interval_hours" -> if (!only("hours")) {
                null
            } else {
                number(m["hours"])
                    ?.takeIf { it.length in 1..4 && it.all(Char::isDigit) }
                    ?.toInt()
                    ?.takeIf { it in 1..FeatureValue.MAX_INTERVAL_HOURS }
                    ?.let { FeatureValue.IntervalHours(it) }
            }
            else -> null
        }
    }

    private fun condition(node: JsonElement): PresetCondition? {
        val m = node as? JsonObject ?: return null
        return when (string(m["kind"])) {
            "capability" -> if (m.keys != setOf("kind", "id")) {
                null
            } else {
                string(m["id"])?.let(::capabilityId)?.let { PresetCondition.Capability(it) }
            }
            "proof" -> if (m.keys != setOf("kind", "key")) {
                null
            } else {
                string(m["key"])?.takeIf { PresetCondition.PROOF_KEY.matches(it) }?.let { PresetCondition.Proof(it) }
            }
            else -> null
        }
    }

    /** The text of a JSON string, or null for any other element. */
    private fun string(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The text of a JSON number (a primitive that is not a string, true, false or null), or null. */
    private fun number(e: JsonElement?): String? {
        val p = e as? JsonPrimitive ?: return null
        if (p.isString || p.booleanOrNull != null || p.content == "null") return null
        return p.content
    }

    /** A JSON true or false, or null for any other element, also the strings "true" and "false". */
    private fun bool(e: JsonElement): Boolean? = (e as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    // CapabilityId refuses a bad pattern by throwing; the parser turns that into a refusal.
    private fun capabilityId(text: String): CapabilityId? =
        try {
            CapabilityId(text)
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun invalid(reason: String) = PresetParseResult.Invalid(reason)
    private fun bad(reason: String) = EntryResult.Bad(reason)
}

/** The result of reading the three preset files. */
sealed interface PresetSetResult {
    data class Ok(val presets: PresetSet) : PresetSetResult
    data class Invalid(val reason: String) : PresetSetResult
}
