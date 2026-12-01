package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.baseline.stats.BaselineConfig

/**
 * Reads the engine settings from the baselines config file (`analyzer-config/baselines.yaml`):
 * the top-level `learning_days` and the `alpha_per_day` of the `drift` map.
 *
 * Only these two values are read, so a small line reader is enough: the file keeps them as plain
 * numbers on one line each. A value that is missing, not a number or out of the engine range keeps
 * the engine default for that value, and the problem is returned so the caller can log it. It never
 * throws.
 */
object BaselinesConfigReader {
    /** The asset path of the config file. */
    const val ASSET: String = "analyzer-config/baselines.yaml"

    /**
     * The engine settings of the file and the problems found.
     *
     * @property config The settings to use.
     * @property problems What was missing or not valid. Empty when both values were read.
     */
    data class Result(val config: BaselineConfig, val problems: List<String>)

    private val LEARNING_DAYS = Regex("""^learning_days:\s*([0-9]{1,4})\s*(#.*)?$""")
    private val DRIFT = Regex("""^drift:\s*\{(.*)\}\s*(#.*)?$""")
    private val ALPHA = Regex("""(?:^|[\s,])alpha_per_day:\s*([0-9]*\.?[0-9]+)\s*(?:,|$)""")

    /** Reads [text], the content of the config file. */
    fun parse(text: String): Result {
        val problems = ArrayList<String>()
        var learningDays: Int? = null
        var alpha: Double? = null
        for (line in text.lineSequence()) {
            // Top-level keys only: an indented line belongs to a list or map.
            if (line.startsWith(" ") || line.startsWith("\t")) continue
            LEARNING_DAYS.matchEntire(line.trimEnd())?.let { learningDays = it.groupValues[1].toIntOrNull() }
            DRIFT.matchEntire(line.trimEnd())?.let { drift ->
                alpha = ALPHA.find(drift.groupValues[1].trim())?.groupValues?.get(1)?.toDoubleOrNull()
            }
        }
        val defaults = BaselineConfig()
        val days = learningDays.takeIf { it != null && valid { defaults.copy(learningDays = it) } }
        if (days == null) problems += "learning_days is missing or out of range; the default is used."
        val weight = alpha.takeIf { it != null && valid { defaults.copy(ewmaAlphaPerDay = it) } }
        if (weight == null) problems += "drift.alpha_per_day is missing or out of range; the default is used."
        val config = defaults.copy(
            learningDays = days ?: defaults.learningDays,
            ewmaAlphaPerDay = weight ?: defaults.ewmaAlphaPerDay,
        )
        return Result(config, problems)
    }

    private fun valid(build: () -> BaselineConfig): Boolean = runCatching(build).isSuccess
}
