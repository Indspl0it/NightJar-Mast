package dev.nightjar.mast.detection.incident_correlator.unit

/**
 * A reference model of the correlation rules, built only from the settings in
 * `incident-correlator.yaml`. The config and rule checks of this module use it, so they prove that
 * the shipped settings are complete and consistent. The detection module cannot depend on the
 * correlator engine, so the design scenarios run through the real engine in the replay module tests.
 */
internal enum class Verdict(val yamlName: String) {
    INFO("info"),
    WORTH_A_LOOK("worth_a_look"),
    LIKELY_ATTACK("likely_attack"),
    ;

    /** This verdict lowered by [steps], never below [INFO]. */
    fun lowered(steps: Int): Verdict = entries[(ordinal - steps.coerceAtLeast(0)).coerceAtLeast(0)]

    companion object {
        fun of(name: String): Verdict =
            entries.firstOrNull { it.yamlName == name } ?: throw AssertionError("\"$name\" is not a verdict")
    }
}

/** A signal class, weakest first. */
internal enum class SignalStrength(val yamlName: String) {
    WEAK("weak"),
    MEDIUM("medium"),
    STRONG("strong"),
}

/** The evidence counts of one incident after the counting rules. */
internal data class Counts(val strong: Int, val medium: Int, val weak: Int, val sameTower: Boolean) {
    fun of(strength: String): Int = when (strength) {
        SignalStrength.STRONG.yamlName -> strong
        SignalStrength.MEDIUM.yamlName -> medium
        SignalStrength.WEAK.yamlName -> weak
        else -> throw AssertionError("\"$strength\" is not a signal class")
    }
}

/** One verdict rule of the config. A count that the rule does not name has no limit. */
internal data class VerdictRule(
    val verdict: Verdict,
    val reason: String,
    val min: Map<String, Int>,
    val max: Map<String, Int>,
    val sameTower: Boolean,
) {
    fun matches(counts: Counts): Boolean =
        min.all { (k, v) -> counts.of(k) >= v } &&
            max.all { (k, v) -> counts.of(k) <= v } &&
            (!sameTower || counts.sameTower)
}

/** One signal that reaches the correlator. */
internal data class ModelSignal(
    val sim: Int,
    val cluster: String,
    val key: String,
    val strength: SignalStrength,
    val atMinute: Double,
    val sourceEvent: String? = null,
    val gatesFired: Int = 0,
)

/**
 * One incident of the model.
 *
 * @property signals every signal of the incident, in time order.
 * @property timelineRows one row per signal key: repeats of a key fold into its row.
 * @property repeatCount the number of signals of each key.
 */
internal data class ModelIncident(
    val sim: Int,
    val cluster: String,
    val signals: List<ModelSignal>,
    val counts: Counts,
    val verdict: Verdict,
    val reason: String?,
    val notify: Boolean,
    val configVersion: Int,
)

/** The settings of `incident-correlator.yaml` that the model uses. */
internal class CorrelationSettings(val config: Map<String, Any>) {
    val version: Int = config.int("version")
    val windowMinutes: Int = config.int("window_minutes")
    val closeAfterQuietMinutes: Int = config.int("close_after_quiet_minutes")
    val gatesLowerSteps: Int = config.int("gates_lower_steps")
    val gatesMayRaise: Boolean = config.bool("gates_may_raise")
    val defaultVerdict: Verdict = Verdict.of(config.text("default_verdict"))
    val notifyMinVerdict: Verdict = Verdict.of(config.text("notify_min_verdict"))
    val dedupe: String = config.text("dedupe")
    val sameDetectorRepeat: String = config.text("same_detector_repeat")
    val groupBy: List<String> = config.texts("group_by")

    val rules: List<VerdictRule> = config.maps("verdict_rules").map { rule ->
        VerdictRule(
            verdict = Verdict.of(rule.text("verdict")),
            reason = resourceRef(rule.text("reason")),
            min = counts(rule, "min"),
            max = if (rule.containsKey("max")) counts(rule, "max") else emptyMap(),
            sameTower = rule.containsKey("same_tower") && rule.bool("same_tower"),
        )
    }

    private fun counts(rule: Map<String, Any>, key: String): Map<String, Int> =
        rule.map(key).mapValues { (name, _) -> rule.map(key).int(name) }.also { limits ->
            for (name in limits.keys) {
                if (SignalStrength.entries.none { it.yamlName == name }) throw AssertionError("\"$name\" is not a signal class")
            }
        }

    /** The first rule that matches [counts], or null for the default verdict. */
    fun ruleFor(counts: Counts): VerdictRule? = rules.firstOrNull { it.matches(counts) }

    /** The verdict for [counts] before the gates. */
    fun verdictFor(counts: Counts): Verdict = ruleFor(counts)?.verdict ?: defaultVerdict

    /**
     * The verdict after [gatesFired] gates. All gates together lower it by at most
     * [gatesLowerSteps] steps. Gates never raise it and never go below info.
     */
    fun gated(verdict: Verdict, gatesFired: Int): Verdict =
        if (gatesFired <= 0) verdict else verdict.lowered(gatesLowerSteps)

    /**
     * The counts of [signals] after the counting rules: two signals that cite the same source event
     * count once at the higher class, and repeats of one signal key count once at the highest class
     * of that key. The signals are in one group, so they share one tower cluster.
     */
    fun countsOf(signals: List<ModelSignal>): Counts {
        check(dedupe == "source_event") { "The model knows only dedupe source_event, not $dedupe" }
        check(sameDetectorRepeat == "count_once") { "The model knows only count_once, not $sameDetectorRepeat" }
        // One item per source event (a signal with no source event is its own item).
        val bySource = signals.withIndex().groupBy({ it.value.sourceEvent ?: "#${it.index}" }, { it.value })
            .values.map { group -> group.maxBy { it.strength.ordinal } }
        // Repeats of one key count once, at the highest class of the key.
        val byKey = bySource.groupBy { it.key }.values.map { group -> group.maxBy { it.strength.ordinal } }
        return Counts(
            strong = byKey.count { it.strength == SignalStrength.STRONG },
            medium = byKey.count { it.strength == SignalStrength.MEDIUM },
            weak = byKey.count { it.strength == SignalStrength.WEAK },
            sameTower = signals.map { it.cluster }.distinct().size <= 1,
        )
    }

    /**
     * Groups [signals] into incidents by SIM and tower cluster. A signal joins the open incident of
     * its group when it comes within [windowMinutes] of the last signal of that incident and the
     * incident has not closed ([closeAfterQuietMinutes] without a signal). Otherwise it starts a
     * new incident.
     */
    fun correlate(signals: List<ModelSignal>): List<ModelIncident> {
        check(groupBy == listOf("sim", "tower_cluster")) { "The model groups by SIM and tower cluster only" }
        val open = LinkedHashMap<Pair<Int, String>, MutableList<ModelSignal>>()
        val done = ArrayList<List<ModelSignal>>()
        for (signal in signals.sortedBy { it.atMinute }) {
            val group = signal.sim to signal.cluster
            val current = open[group]
            val gap = current?.let { signal.atMinute - it.last().atMinute }
            if (current != null && gap != null && gap <= windowMinutes && gap <= closeAfterQuietMinutes) {
                current += signal
            } else {
                current?.let { done += it.toList() }
                open[group] = mutableListOf(signal)
            }
        }
        done += open.values.map { it.toList() }
        return done.map { incident(it) }.sortedWith(compareBy({ it.signals.first().atMinute }, { it.sim }))
    }

    private fun incident(signals: List<ModelSignal>): ModelIncident {
        val counts = countsOf(signals)
        val rule = ruleFor(counts)
        val verdict = gated(rule?.verdict ?: defaultVerdict, signals.maxOf { it.gatesFired })
        return ModelIncident(
            sim = signals.first().sim,
            cluster = signals.first().cluster,
            signals = signals,
            counts = counts,
            verdict = verdict,
            reason = rule?.reason,
            notify = verdict >= notifyMinVerdict,
            configVersion = version,
        )
    }

    companion object {
        fun shipped(): CorrelationSettings = CorrelationSettings(ConfigYaml.read("incident-correlator"))
    }
}
