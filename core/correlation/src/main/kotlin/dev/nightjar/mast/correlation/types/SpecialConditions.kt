package dev.nightjar.mast.correlation.types

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.correlation.verdict.CountedSignal
import dev.nightjar.mast.correlation.verdict.VerdictEngine
import dev.nightjar.mast.correlation.verdict.VerdictResult
import dev.nightjar.mast.correlation.verdict.VerdictSignal

/**
 * A counted signal of another incident on the same SIM and cluster.
 *
 * @property incidentId the ID of the other incident.
 * @property signal the counted signal.
 * @property atMs the wall-clock time of the signal, in milliseconds.
 */
public data class NearbySignal(
    public val incidentId: Long,
    public val signal: CountedSignal,
    public val atMs: Long,
)

/**
 * The verdict of an incident after the card and its special condition.
 *
 * @property card the chosen card, or null when no card feeds the incident.
 * @property incidentType the incident type: the type of [card], else Info.
 * @property verdict the verdict after the condition and the gates.
 * @property verdictBeforeGates the verdict after the condition, before the gates.
 * @property linked the signals of other incidents that count in this incident, each once.
 * @property capped true when the condition did not hold and the verdict was capped: at Worth a
 *   look, or at Info only for a service loss with no strong signal.
 */
public data class TypedVerdict(
    public val card: IncidentTypeCard?,
    public val incidentType: IncidentType,
    public val verdict: Verdict,
    public val verdictBeforeGates: Verdict,
    public val linked: List<NearbySignal>,
    public val capped: Boolean,
)

/**
 * Applies the card of an incident and its special condition to the verdict.
 *
 * - [CardCondition.LINKED_STRONG] (no shipped card uses it now): Threat needs a strong signal from
 *   another incident on the same SIM and cluster within [LINK_WINDOW_MS]. That signal is linked and
 *   counts once. Without it, the general rule applies but the verdict is capped at Suspicious.
 * - [CardCondition.DOWNGRADE_STRONG] (service dropped): Threat needs a strong signal with
 *   the downgrade tag (or of the forced-onto-2G type) in this incident or in a linked one within
 *   [LINK_WINDOW_MS]. Without it, the verdict is capped at Suspicious. A service loss alone is Info
 *   only: when the incident has no strong signal at all (no downgrade, no cipher change, no identity
 *   request), only medium and weak service signals remain. A loss in the radio start-up after a
 *   reboot looks like this, so it does not rise above Info only.
 * - [CardCondition.REPEAT_SAME_CLUSTER] (modem crashed) acts on the signal class before the
 *   verdict, see [ModemCrashHistory]. Here it changes nothing.
 *
 * The caller gives the counted signals of the other incidents on the same SIM and cluster; this
 * class drops those outside the window. The gate step runs after the condition: when an applicable
 * gate fired, the verdict drops one step. Stateless and thread-safe.
 */
public class SpecialConditions(private val selector: IncidentTypeSelector) {

    /**
     * The typed verdict of [result] at [nowMs], with [nearby] signals of other incidents. [signals]
     * are all signals of the incident: they give the type when no signal counts.
     */
    public fun apply(
        result: VerdictResult,
        nearby: List<NearbySignal>,
        nowMs: Long,
        signals: List<VerdictSignal> = emptyList(),
    ): TypedVerdict {
        val card = selector.select(result.counted)
        val type = card?.incidentType ?: selector.fallbackType(result.counted, signals)
        val inWindow = nearby.filter { it.atMs <= nowMs && nowMs - it.atMs <= LINK_WINDOW_MS }
        val own = result.counted.map { it.key }.toSet()
        return when (card?.requires) {
            CardCondition.LINKED_STRONG -> {
                val linked = distinctNew(inWindow.filter { it.signal.signalClass == SignalClass.STRONG }, own)
                typed(card, type, result, linked, capWhenUnmet = linked.isEmpty())
            }
            CardCondition.DOWNGRADE_STRONG -> {
                val linked = distinctNew(inWindow.filter { isDowngradeStrong(it.signal) }, own)
                val met = linked.isNotEmpty() || result.counted.any(::isDowngradeStrong)
                val alone = !met && (result.counted + linked.map { it.signal }).none { it.signalClass == SignalClass.STRONG }
                typed(card, type, result, linked, capWhenUnmet = !met, infoOnly = alone)
            }
            CardCondition.REPEAT_SAME_CLUSTER, null ->
                TypedVerdict(card, type, result.verdict, result.verdictBeforeGates, emptyList(), capped = false)
        }
    }

    private fun typed(
        card: IncidentTypeCard,
        type: IncidentType,
        result: VerdictResult,
        linked: List<NearbySignal>,
        capWhenUnmet: Boolean,
        infoOnly: Boolean = false,
    ): TypedVerdict {
        val combined = result.counted + linked.map { it.signal }
        val rule = VerdictEngine.ruleVerdict(combined)
        val beforeGates = when {
            infoOnly -> Verdict.INFO
            capWhenUnmet && rule == Verdict.LIKELY_ATTACK -> Verdict.WORTH_A_LOOK
            else -> rule
        }
        val gateFired = result.gates.any { it.fired && it.applicable }
        val verdict = if (gateFired) VerdictEngine.oneStepLower(beforeGates) else beforeGates
        return TypedVerdict(
            card = card,
            incidentType = type,
            verdict = verdict,
            verdictBeforeGates = beforeGates,
            linked = linked,
            capped = (capWhenUnmet && rule == Verdict.LIKELY_ATTACK) || (infoOnly && rule != Verdict.INFO),
        )
    }

    /** One nearby signal per count key not already counted here: the earliest. */
    private fun distinctNew(signals: List<NearbySignal>, own: Set<String>): List<NearbySignal> =
        signals.filter { it.signal.key !in own }
            .sortedWith(compareBy<NearbySignal> { it.atMs }.thenBy { it.incidentId })
            .distinctBy { it.signal.key }

    public companion object {
        /** How far back a signal of another incident can be linked: 30 min. */
        public const val LINK_WINDOW_MS: Long = 30L * 60L * 1000L

        /** True when [signal] is strong and a downgrade: it has the downgrade tag or the 2G type. */
        public fun isDowngradeStrong(signal: CountedSignal): Boolean =
            signal.signalClass == SignalClass.STRONG &&
                (VerdictEngine.DOWNGRADE_TAG in signal.tags ||
                    signal.source.signal.incidentType == IncidentType.FORCED_2G)
    }
}
