package dev.nightjar.mast.correlation.types

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.correlation.verdict.CountedSignal
import dev.nightjar.mast.correlation.verdict.VerdictSignal

/**
 * Chooses the incident type of an incident from its counted signals.
 *
 * Rules, in this order:
 * 1. Only cards whose feeds contain the highest-class counted signal take part. When several
 *    counted signals have the highest class, a card takes part when it feeds any of them.
 * 2. The card that feeds more of the counted signals wins.
 * 3. Still tied: the card of the incident type that the analyzer gave the highest-class signal
 *    wins, so a lone null cipher is "Encryption switched off" and not a card that only lists it
 *    as a supporting signal.
 * 4. Still tied: the table order, with `device-integrity` last.
 *
 * When no card feeds the highest-class signal, the incident has no card and takes the type of that
 * signal (see [fallbackType]).
 * The selector has no state and is safe to call from many threads.
 */
public class IncidentTypeSelector(cards: List<IncidentTypeCard>) {
    private val cards: List<IncidentTypeCard> = cards.sortedBy { it.order }

    /** The cards, in table order. */
    public val all: List<IncidentTypeCard> get() = cards

    /** The card with [id], or null. */
    public fun card(id: String): IncidentTypeCard? = cards.firstOrNull { it.id == id }

    /** The card of [type], or null. */
    public fun cardOf(type: IncidentType): IncidentTypeCard? = cards.firstOrNull { it.incidentType == type }

    /** The chosen card for [counted], or null when no card feeds the highest-class signal. */
    public fun select(counted: List<CountedSignal>): IncidentTypeCard? {
        val highest = counted.maxOfOrNull { rank(it.signalClass) } ?: return null
        val top = counted.filter { rank(it.signalClass) == highest }
        val candidates = cards.filter { card -> top.any { feeds(card, it) } }
        if (candidates.isEmpty()) return null
        val topTypes = top.map { it.source.signal.incidentType }.toSet()
        return candidates.minWithOrNull(
            compareByDescending<IncidentTypeCard> { card -> counted.count { feeds(card, it) } }
                .thenBy { card -> if (card.incidentType in topTypes) 0 else 1 }
                .thenBy { it.order },
        )
    }

    /**
     * The incident type for [counted]: the type of the chosen card, else [fallbackType]. [all] are
     * the signals of the incident, counted or not.
     */
    public fun typeOf(counted: List<CountedSignal>, all: List<VerdictSignal> = emptyList()): IncidentType =
        select(counted)?.incidentType ?: fallbackType(counted, all)

    /**
     * The incident type when no card feeds the highest-class counted signal: the type of that
     * signal. Every incident names a real type, so it has a category.
     *
     * With no counted signal (the incident holds only corroboration or signals that do not count)
     * the type of the highest-class signal of [all] decides. On a tie the first signal wins. With no
     * signal at all (this does not happen for a stored incident) the type is
     * [IncidentType.DEVICE_INTEGRITY], the category of notes about NightJar itself.
     */
    public fun fallbackType(counted: List<CountedSignal>, all: List<VerdictSignal> = emptyList()): IncidentType {
        val top = counted.maxWithOrNull(compareBy { rank(it.signalClass) })
        if (top != null) return top.source.signal.incidentType
        val any = all.maxWithOrNull(compareBy { rank(it.signal.signalClass) })
        return any?.signal?.incidentType ?: IncidentType.DEVICE_INTEGRITY
    }

    public companion object {
        /** True when [card] has a feed for the class and one of the match terms of [signal]. */
        public fun feeds(card: IncidentTypeCard, signal: CountedSignal): Boolean {
            val terms = matchTerms(signal)
            return card.feeds.any { it.signalClass == signal.signalClass && it.term in terms }
        }

        /**
         * The match terms of [signal]: its tags, its phenomenon and the first part of it, the
         * signal key of every kept member and the key of its incident type.
         */
        public fun matchTerms(signal: CountedSignal): Set<String> {
            val source = signal.source.signal
            val terms = LinkedHashSet<String>(signal.tags)
            terms += source.phenomenon
            terms += source.phenomenon.substringBefore('.')
            source.members.forEach { terms += it.finding.signalKey }
            terms += source.incidentType.key
            return terms
        }

        private fun rank(signalClass: SignalClass): Int = when (signalClass) {
            SignalClass.CORROBORATION -> 0
            SignalClass.WEAK -> 1
            SignalClass.MEDIUM -> 2
            SignalClass.STRONG -> 3
        }
    }
}
