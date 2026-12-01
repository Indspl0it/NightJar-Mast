package dev.nightjar.mast.policy.model

import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel

/**
 * One protection level preset: the desired value of every feature at [level]. It is the data of
 * one file in `assets/presets/`.
 */
data class Preset(val level: Level, val entries: List<PresetEntry>) {
    init {
        require(entries.isNotEmpty()) { "A preset needs at least one entry." }
        require(entries.map { it.key }.toSet().size == entries.size) { "Two preset entries have the same key." }
    }

    private val byKey: Map<String, PresetEntry> = entries.associateBy { it.key }

    /** The entry of [key], or null. */
    fun entry(key: String): PresetEntry? = byKey[key]

    /** The feature keys, sorted. */
    val keys: List<String> = entries.map { it.key }.sorted()
}

/**
 * The value of one feature in one preset.
 *
 * @property key The feature key, a descriptive name such as `block_2g`.
 * @property value The value when [conditions] hold, or when there are none.
 * @property capabilities The capabilities that the feature needs. When one does not work, the
 *   feature resolves to unavailable.
 * @property minInstallLevel The install level that the feature needs.
 * @property shield True when the user can turn the feature on as a shield at this level.
 * @property conditions The conditions of a conditional cell. Empty for a plain cell.
 * @property conditionMatch Whether all or any of [conditions] must hold.
 * @property whenUnmet The value when the conditions do not hold. Null only when there are no conditions.
 */
data class PresetEntry(
    val key: String,
    val value: FeatureValue,
    val capabilities: Set<CapabilityId>,
    val minInstallLevel: InstallLevel,
    val shield: Boolean = false,
    val conditions: List<PresetCondition> = emptyList(),
    val conditionMatch: ConditionMatch = ConditionMatch.ALL,
    val whenUnmet: FeatureValue? = null,
) {
    init {
        require(FEATURE_KEY.matches(key)) { "Not a feature key: \"$key\"" }
        require(conditions.isEmpty() == (whenUnmet == null)) {
            "A conditional cell needs a value for unmet conditions, and a plain cell has none: $key"
        }
    }

    companion object {
        /** A feature key: lower snake case, at most 64 characters. */
        val FEATURE_KEY: Regex = Regex("^[a-z][a-z0-9_]{0,63}$")
    }
}

/** One condition of a conditional preset cell. */
sealed interface PresetCondition {
    /** The capability [id] must work. */
    data class Capability(val id: CapabilityId) : PresetCondition

    /** The proof flag [key] (for example `lpp_gating.restore_proven`) must be true. */
    data class Proof(val key: String) : PresetCondition {
        init {
            require(PROOF_KEY.matches(key)) { "Not a proof key: \"$key\"" }
        }
    }

    companion object {
        val PROOF_KEY: Regex = Regex("^[a-z][a-z0-9_]*(\\.[a-z0-9_]+)+$")
    }
}

enum class ConditionMatch(val key: String) {
    ALL("all"),
    ANY("any"),
    ;

    companion object {
        fun fromKey(key: String): ConditionMatch? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The three presets. Every preset names the same features, so that a level change never leaves a
 * feature without a value.
 */
data class PresetSet(val watch: Preset, val guard: Preset, val lockdown: Preset) {
    init {
        require(watch.level == Level.WATCH && guard.level == Level.GUARD && lockdown.level == Level.LOCKDOWN) {
            "The presets are not for Detect, Prevent and Lockdown in this order."
        }
        require(watch.keys == guard.keys && guard.keys == lockdown.keys) { "The presets name different features." }
    }

    /** The feature keys, sorted. */
    val keys: List<String> get() = guard.keys

    fun forLevel(level: Level): Preset = when (level) {
        Level.WATCH -> watch
        Level.GUARD -> guard
        Level.LOCKDOWN -> lockdown
    }
}
