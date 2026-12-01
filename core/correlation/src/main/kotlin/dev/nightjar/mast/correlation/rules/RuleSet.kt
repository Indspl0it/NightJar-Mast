package dev.nightjar.mast.correlation.rules

import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.correlation.signal.Signal
import dev.nightjar.mast.correlation.signal.SignalSummary
import dev.nightjar.mast.correlation.signal.independentSignals

/**
 * The loaded correlation rules, in ID order.
 *
 * [apply] raises classes and attaches incident types. [summaryOf] counts the independent signals
 * like [SignalSummary.of], but a strong signal that a rule gives more weight counts as that many
 * strong signals. Both are pure and give the same result for the same input.
 */
public class RuleSet(rules: List<CorrelationRule>) {

    /** The rules, in ID order. */
    public val rules: List<CorrelationRule> = rules.sortedBy { it.id }

    /** The rules that apply to [signal], in ID order. None for a signal that does not count. */
    public fun matching(signal: Signal): List<CorrelationRule> =
        if (!signal.countsForVerdict) emptyList() else rules.filter { it.match.matches(signal) }

    /**
     * Returns [signals] in the same order, each with the effect of its matching rules:
     * - every raise in ID order (each raise is recorded in the mapping path with the rule ID, and a
     *   raise to a class that is not stronger changes nothing);
     * - the incident type of the first matching rule that sets one.
     */
    public fun apply(signals: List<Signal>): List<Signal> = signals.map { signal ->
        val matching = matching(signal)
        if (matching.isEmpty()) return@map signal
        var out = signal
        for (rule in matching) {
            val to = rule.raiseTo ?: continue
            out = out.raisedByRule(rule.id, to)
        }
        val type = matching.firstNotNullOfOrNull { it.incidentType }
        if (type != null && type != out.incidentType) out.copy(incidentType = type) else out
    }

    /** The highest strong weight of the rules that apply to [signal], or 1. */
    public fun strongWeightOf(signal: Signal): Int = matching(signal).maxOfOrNull { it.strongWeight } ?: 1

    /**
     * Counts the independent signals of [signals], after [apply]. A strong signal counts
     * [strongWeightOf] times. Signals that do not count towards a verdict are counted as excluded.
     */
    public fun summaryOf(signals: List<Signal>): SignalSummary {
        val ruled = apply(signals)
        val base = SignalSummary.of(ruled)
        val extra = independentSignals(ruled)
            .filter { it.signalClass == SignalClass.STRONG }
            .sumOf { strongWeightOf(it) - 1 }
        return base.copy(strong = base.strong + extra)
    }
}
