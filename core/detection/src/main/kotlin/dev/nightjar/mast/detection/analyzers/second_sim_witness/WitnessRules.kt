package dev.nightjar.mast.detection.analyzers.second_sim_witness

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigYaml

/** How the other SIM must behave for a witness rule to give `same`. */
enum class WitnessMatch(val yamlName: String) {
    /** The other SIM moves to an older network type, or loses service, within the window. */
    NET_TYPE_CHANGE_OR_SERVICE_LOSS("net_type_change_or_service_loss"),

    /** The other SIM sees a system information change or a barred cell on its own tower. */
    SAME_CHANGE_OWN_CELL("same_change_own_cell"),

    /** The other SIM has a finding with the same signal key. */
    SAME_BEHAVIOUR("same_behaviour"),
}

/**
 * One witness rule.
 *
 * @property id the rule ID.
 * @property signals the signal keys (finding reasons) that the rule covers.
 * @property match how the other SIM must behave.
 * @property windowNs the time window before and after the signal, in nanoseconds.
 * @property lowers true when a `same` result may lower the verdict. False: the result is recorded
 *   only.
 */
data class WitnessRule(
    val id: String,
    val signals: Set<String>,
    val match: WitnessMatch,
    val windowNs: Long,
    val lowers: Boolean,
)

/**
 * The string resource keys (without `@string/`) of the witness results.
 *
 * @property same the other SIM saw the same thing.
 * @property different the other SIM was not affected.
 * @property unknownSameNetwork both SIMs use the same home network.
 * @property notAvailable no independent second SIM, or the result is not known.
 */
data class WitnessStrings(
    val same: String,
    val different: String,
    val unknownSameNetwork: String,
    val notAvailable: String,
)

/**
 * The witness rules of the `second-sim-witness.yaml` config.
 *
 * @property rules the rules. A signal key is in at most one rule.
 * @property strings the result strings.
 */
data class WitnessRules(val rules: List<WitnessRule>, val strings: WitnessStrings) {
    /** The rule that covers [signalKey], or null when no rule lists it (record only). */
    fun ruleFor(signalKey: String): WitnessRule? = rules.firstOrNull { signalKey in it.signals }

    /** The longest rule window, in nanoseconds, or 0 when there is no rule. */
    val maxWindowNs: Long get() = rules.maxOfOrNull { it.windowNs } ?: 0L

    companion object {
        /** The config asset path inside the app assets. */
        const val ASSET: String = "analyzer-config/second-sim-witness.yaml"

        /** The longest config text that [parse] reads, in characters. */
        const val MAX_CHARS: Int = 64 * 1024

        /** The most rules that [parse] reads. */
        const val MAX_RULES: Int = 64

        /** The longest rule window: 1 hour. */
        const val MAX_WINDOW_NS: Long = 3_600_000_000_000L

        private const val INDEPENDENCE = "different_home_network"
        private const val UNLISTED = "record_only"
        private const val MAX_LOWERING_STEPS = "1"
        private const val STRING_PREFIX = "@string/"
        private val WORD = Regex("^[a-z][a-z0-9_]{0,63}$")
        private val WINDOW = Regex("^([0-9]{1,6})(s|m|h)$")
        private val LIST = Regex("^\\[(.*)]$")
        private val TOP_KEYS = setOf("id", "kind", "version", "independence", "max_lowering_steps", "unlisted_signal", "rules", "strings")
        private val RULE_KEYS = setOf("id", "signals", "match", "window", "lowers")
        private val STRING_KEYS = setOf("same", "different", "unknown_same_network", "not_available")

        /**
         * Reads the witness config in [text]. Returns the rules, or an error that names the first
         * problem. Never throws. The reader takes the block form that the config uses: top-level
         * keys, a `rules` list of maps with flow lists for `signals`, and a `strings` map.
         */
        fun parse(text: String): WitnessRulesResult {
            if (text.length > MAX_CHARS) return WitnessRulesResult.Error("The config is longer than $MAX_CHARS characters.")
            val header = try {
                AnalyzerConfigYaml.readHeader(text)
            } catch (e: Exception) {
                return WitnessRulesResult.Error("The config header does not parse: ${e.message}")
            }
            if (header.kind != AnalyzerConfigKind.WITNESS_CONFIG) return WitnessRulesResult.Error("The config kind is not witness_config.")
            val top = LinkedHashMap<String, String>()
            val rules = ArrayList<LinkedHashMap<String, String>>()
            val strings = LinkedHashMap<String, String>()
            var section: String? = null
            for ((index, raw) in text.lines().withIndex()) {
                val number = index + 1
                if (raw.isBlank() || raw.trimStart().startsWith("#")) continue
                if (raw.contains('\t')) return WitnessRulesResult.Error("Line $number: tabs are not allowed.")
                val indent = raw.length - raw.trimStart().length
                val line = raw.trim()
                if (indent == 0) {
                    val (key, value) = pair(line) ?: return WitnessRulesResult.Error("Line $number: expected 'key: value'.")
                    if (key !in TOP_KEYS) return WitnessRulesResult.Error("Line $number: unknown key '$key'.")
                    if (top.containsKey(key)) return WitnessRulesResult.Error("Line $number: '$key' is given twice.")
                    top[key] = value
                    section = if (value.isEmpty()) key else null
                    continue
                }
                when (section) {
                    "rules" -> {
                        val body = if (line.startsWith("- ")) {
                            if (rules.size >= MAX_RULES) return WitnessRulesResult.Error("Line $number: more than $MAX_RULES rules.")
                            rules += LinkedHashMap()
                            line.removePrefix("- ").trim()
                        } else {
                            line
                        }
                        val rule = rules.lastOrNull() ?: return WitnessRulesResult.Error("Line $number: a rule must start with '- '.")
                        val (key, value) = pair(body) ?: return WitnessRulesResult.Error("Line $number: expected 'key: value'.")
                        if (key !in RULE_KEYS) return WitnessRulesResult.Error("Line $number: unknown rule key '$key'.")
                        if (rule.containsKey(key)) return WitnessRulesResult.Error("Line $number: '$key' is given twice.")
                        rule[key] = value
                    }
                    "strings" -> {
                        val (key, value) = pair(line) ?: return WitnessRulesResult.Error("Line $number: expected 'key: value'.")
                        if (key !in STRING_KEYS) return WitnessRulesResult.Error("Line $number: unknown string key '$key'.")
                        if (strings.containsKey(key)) return WitnessRulesResult.Error("Line $number: '$key' is given twice.")
                        strings[key] = value
                    }
                    else -> return WitnessRulesResult.Error("Line $number: an indented line outside 'rules' or 'strings'.")
                }
            }
            if (top["independence"] != INDEPENDENCE) return WitnessRulesResult.Error("independence must be $INDEPENDENCE.")
            if (top["max_lowering_steps"] != MAX_LOWERING_STEPS) return WitnessRulesResult.Error("max_lowering_steps must be 1.")
            if (top["unlisted_signal"] != UNLISTED) return WitnessRulesResult.Error("unlisted_signal must be $UNLISTED.")
            val parsed = ArrayList<WitnessRule>()
            for ((index, map) in rules.withIndex()) {
                val rule = rule(map) ?: return WitnessRulesResult.Error("Rule ${index + 1} is not valid.")
                if (parsed.any { it.id == rule.id }) return WitnessRulesResult.Error("The rule ID '${rule.id}' is given twice.")
                val shared = parsed.flatMap { it.signals }.intersect(rule.signals)
                if (shared.isNotEmpty()) return WitnessRulesResult.Error("The signals $shared are in more than one rule.")
                parsed += rule
            }
            if (parsed.isEmpty()) return WitnessRulesResult.Error("The config has no rule.")
            val missing = "Each of $STRING_KEYS needs an @string/ value."
            val texts = WitnessStrings(
                same = stringKey(strings["same"]) ?: return WitnessRulesResult.Error(missing),
                different = stringKey(strings["different"]) ?: return WitnessRulesResult.Error(missing),
                unknownSameNetwork = stringKey(strings["unknown_same_network"]) ?: return WitnessRulesResult.Error(missing),
                notAvailable = stringKey(strings["not_available"]) ?: return WitnessRulesResult.Error(missing),
            )
            return WitnessRulesResult.Ok(WitnessRules(parsed, texts))
        }

        private fun rule(map: Map<String, String>): WitnessRule? {
            if (map.keys != RULE_KEYS) return null
            val id = map.getValue("id").takeIf { WORD.matches(it) } ?: return null
            val list = LIST.find(map.getValue("signals"))?.groupValues?.get(1) ?: return null
            val signals = list.split(',').map { it.trim() }
            if (signals.isEmpty() || signals.any { !WORD.matches(it) } || signals.toSet().size != signals.size) return null
            val match = WitnessMatch.entries.firstOrNull { it.yamlName == map.getValue("match") } ?: return null
            val window = WINDOW.find(map.getValue("window")) ?: return null
            val amount = window.groupValues[1].toLong()
            val unitNs = when (window.groupValues[2]) {
                "s" -> SECOND_NS
                "m" -> 60 * SECOND_NS
                else -> 3_600 * SECOND_NS
            }
            val windowNs = amount * unitNs
            if (windowNs <= 0 || windowNs > MAX_WINDOW_NS) return null
            val lowers = when (map.getValue("lowers")) {
                "true" -> true
                "false" -> false
                else -> return null
            }
            return WitnessRule(id, signals.toSet(), match, windowNs, lowers)
        }

        /** `key: value` with surrounding quotes removed from the value, or null. */
        private fun pair(line: String): Pair<String, String>? {
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            val key = line.substring(0, colon).trim()
            if (!WORD.matches(key)) return null
            return key to unquote(line.substring(colon + 1).trim())
        }

        private fun unquote(value: String): String =
            if (value.length >= 2 && value.first() == '"' && value.last() == '"') value.substring(1, value.length - 1) else value

        private fun stringKey(value: String?): String? =
            value?.takeIf { it.startsWith(STRING_PREFIX) }?.removePrefix(STRING_PREFIX)?.takeIf { WORD.matches(it) }

        private const val SECOND_NS: Long = 1_000_000_000L
    }
}

/** The result of [WitnessRules.parse]. */
sealed interface WitnessRulesResult {
    /** The config parsed. */
    data class Ok(val rules: WitnessRules) : WitnessRulesResult

    /** The config does not parse. [message] names the first problem. */
    data class Error(val message: String) : WitnessRulesResult
}
