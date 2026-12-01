package dev.nightjar.mast.correlation.rules

import android.content.res.AssetManager
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import java.io.IOException

/** One rule file: its name and its text. */
public data class RuleFile(public val name: String, public val text: String)

/** Why a rule file gave no rule. The other files still load. */
public data class RuleError(public val file: String, public val line: Int, public val message: String)

/** The rules that loaded, in ID order, and the files that did not. */
public data class RuleLoadResult(public val rules: RuleSet, public val errors: List<RuleError>)

/**
 * Loads correlation rules from YAML files.
 *
 * A file holds one rule:
 *
 * ```yaml
 * id: cell_authenticity_fail
 * match:
 *   phenomenon: cell.authenticity_fail
 * raise_class: strong
 * strong_weight: 2
 * incident_type: untrusted_tower
 * ```
 *
 * `match` takes `phenomenon`, `analyzer` and `reason`. `raise_class` takes a signal class key,
 * `incident_type` an incident type key, `strong_weight` a whole number from 1 to
 * [CorrelationRule.MAX_WEIGHT]. A file with an unknown key, an unknown value or a broken shape
 * gives no rule and one [RuleError]: a rule that the app cannot read never applies. A second rule
 * with an ID that is already loaded is refused. The loader never throws and reads at most
 * [MAX_FILES] files.
 */
public object CorrelationRuleLoader {

    /** The asset folder of the rule files. */
    public const val ASSET_DIR: String = "correlation-rules"
    public const val MAX_FILES: Int = 64

    private val TOP_KEYS = setOf("id", "match", "raise_class", "incident_type", "strong_weight")
    private val MATCH_KEYS = setOf("phenomenon", "analyzer", "reason")

    /** Loads [files] in name order. */
    public fun load(files: List<RuleFile>): RuleLoadResult {
        val errors = ArrayList<RuleError>()
        val rules = LinkedHashMap<String, CorrelationRule>()
        val sorted = files.sortedBy { it.name }
        if (sorted.size > MAX_FILES) {
            sorted.drop(MAX_FILES).forEach { errors += RuleError(it.name, 0, "More than $MAX_FILES rule files.") }
        }
        for (file in sorted.take(MAX_FILES)) {
            when (val parsed = parseRule(file)) {
                is ParsedRule.Error -> errors += parsed.error
                is ParsedRule.Ok -> if (parsed.rule.id in rules) {
                    errors += RuleError(file.name, 0, "The rule ID '${parsed.rule.id}' is already loaded.")
                } else {
                    rules[parsed.rule.id] = parsed.rule
                }
            }
        }
        return RuleLoadResult(RuleSet(rules.values.sortedBy { it.id }), errors)
    }

    /**
     * Loads every `.yaml` file in [ASSET_DIR]. A file that cannot be read gives a [RuleError]. A
     * missing folder gives no rule and no error.
     */
    public fun fromAssets(assets: AssetManager): RuleLoadResult {
        val names = try {
            assets.list(ASSET_DIR).orEmpty().filter { it.endsWith(".yaml") }.sorted()
        } catch (e: IOException) {
            return RuleLoadResult(RuleSet(emptyList()), listOf(RuleError(ASSET_DIR, 0, "The folder cannot be read.")))
        }
        val files = ArrayList<RuleFile>()
        val errors = ArrayList<RuleError>()
        for (name in names.take(MAX_FILES)) {
            try {
                val text = assets.open("$ASSET_DIR/$name").use { input ->
                    val bytes = input.readNBytes(RuleYaml.MAX_CHARS + 1)
                    String(bytes, Charsets.UTF_8)
                }
                files += RuleFile(name, text)
            } catch (e: IOException) {
                errors += RuleError(name, 0, "The file cannot be read.")
            }
        }
        val loaded = load(files)
        return RuleLoadResult(loaded.rules, errors + loaded.errors)
    }

    private sealed interface ParsedRule {
        data class Ok(val rule: CorrelationRule) : ParsedRule

        data class Error(val error: RuleError) : ParsedRule
    }

    private fun parseRule(file: RuleFile): ParsedRule {
        fun error(message: String, line: Int = 0) = ParsedRule.Error(RuleError(file.name, line, message))
        val document = when (val parsed = RuleYaml.parse(file.text)) {
            is RuleYaml.Result.Error -> return error(parsed.message, parsed.line)
            is RuleYaml.Result.Ok -> parsed.document
        }
        val unknown = document.keys - TOP_KEYS
        if (unknown.isNotEmpty()) return error("Unknown keys: ${unknown.sorted().joinToString()}.")
        if (document.maps.keys.any { it != "match" }) return error("Only 'match' is a block.")
        if ("match" in document.scalars) return error("'match' must be a block.")
        val id = document.scalars["id"] ?: return error("The rule has no 'id'.")
        if (!CorrelationRule.ID.matches(id)) return error("The rule ID '$id' is not a lower-case word.")
        val match = document.maps["match"] ?: return error("The rule has no 'match' block.")
        val unknownMatch = match.keys - MATCH_KEYS
        if (unknownMatch.isNotEmpty()) return error("Unknown match keys: ${unknownMatch.sorted().joinToString()}.")
        val raise = document.scalars["raise_class"]?.let {
            SignalClass.fromKey(it) ?: return error("Unknown signal class '$it'.")
        }
        val type = document.scalars["incident_type"]?.let {
            IncidentType.fromKey(it) ?: return error("Unknown incident type '$it'.")
        }
        val weight = document.scalars["strong_weight"]?.let { text ->
            text.toIntOrNull()?.takeIf { it in 1..CorrelationRule.MAX_WEIGHT }
                ?: return error("'strong_weight' must be a whole number from 1 to ${CorrelationRule.MAX_WEIGHT}.")
        } ?: 1
        if (raise == null && type == null && weight == 1) return error("The rule has no effect.")
        return ParsedRule.Ok(
            CorrelationRule(
                id = id,
                file = file.name,
                match = RuleMatch(
                    phenomenon = match["phenomenon"],
                    analyzerId = match["analyzer"],
                    reason = match["reason"],
                ),
                raiseTo = raise,
                incidentType = type,
                strongWeight = weight,
            ),
        )
    }
}
