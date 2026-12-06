package dev.nightjar.mast.alerts.content

import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.Verdict

/**
 * A text for the user: a string resource key and its format arguments, already formatted. The
 * screen, the notification and the widget resolve it in the current language.
 */
data class TextRef(val key: String, val args: List<String> = emptyList()) {
    init {
        require(key.isNotBlank()) { "A text needs a resource key." }
    }
}

/** How much an alert shows. Each level shows everything of the levels before it. */
enum class AlertLevel {
    /** The notification and the widget: no analyzer names, versions, severities, numbers or IDs. */
    GLANCE,

    /** The Incident screen: also the weighted evidence, the gates and the honest limit. */
    TAP,

    /** The technical view: also the analyzer IDs and versions and the evidence event IDs. */
    TECHNICAL,
}

/** The colour token of a SIM chip. The screens map it to the theme; it is never a colour value. */
enum class SimChip { SIM_1, SIM_2, OTHER_SIM, BOTH_SIMS, DEVICE }

/** The SIM label of an alert, with the chip token. */
data class SimLabel(val text: TextRef, val chip: SimChip)

/** How familiar the tower of the incident is, in plain words. */
enum class TowerPhrase(val key: String) {
    NEW("alert_tower_new"),
    RARE("alert_tower_rare"),
    USUAL("alert_tower_usual"),
}

/** The weight of one evidence signal. */
enum class EvidenceWeight(val key: String) {
    WEAK("alert_weight_weak"),
    MEDIUM("alert_weight_medium"),
    STRONG("alert_weight_strong"),
}

/** One evidence signal: what the analyzer saw (its title) and how much it weighs. */
data class EvidenceLine(val signal: TextRef, val weight: EvidenceWeight)

/** The recommended action: the feature to open and its label. */
data class AlertAction(val featureId: String, val label: TextRef)

/** One analyzer that contributed, for the technical view. */
data class AnalyzerRef(val id: String, val version: Int)

/** The technical details, shown only at [AlertLevel.TECHNICAL]. */
data class TechnicalDetail(val analyzers: List<AnalyzerRef>, val evidenceEventIds: List<Long>)

/**
 * The content of one alert, built once per incident and rendered by the notification, the widget
 * and the Incident screen.
 *
 * Fields that a level does not show are empty or null at that level (see [AlertLevel]).
 *
 * @property harmless the "Can also happen when" lines. Never empty.
 * @property gates the gates that changed the verdict, as their explanation texts.
 * @property gateIds the IDs of those gates.
 * @property cell the first cell of the incident ("Cell 50117"), or null when the incident has none.
 * @property startEpochMs when the incident started, or null when not known. The notification shows it.
 * @property endEpochMs when the incident ended, or null while it goes on or when not known.
 * @property reasons the finding reasons of the incident, as machine keys without duplicates. They are
 *   never shown. The action button needs them, so a SIM setting incident gets no cell action. Every
 *   level keeps them.
 */
data class AlertContent(
    val level: AlertLevel,
    val incidentId: Long,
    val verdict: Verdict,
    val title: TextRef,
    val sim: SimLabel,
    val tower: TextRef?,
    val whenPhrase: TextRef,
    val summary: TextRef,
    val harmless: List<TextRef>,
    val action: AlertAction,
    val evidence: List<EvidenceLine>,
    val gates: List<TextRef>,
    val gateIds: List<GateId>,
    val honestLimit: TextRef?,
    val technical: TechnicalDetail?,
    val cell: TextRef? = null,
    val startEpochMs: Long? = null,
    val endEpochMs: Long? = null,
    val reasons: List<String> = emptyList(),
) {
    init {
        require(harmless.isNotEmpty()) { "An alert needs at least one harmless explanation." }
    }

    /** This content cut to [target]. A level can only be lowered, never raised. */
    fun at(target: AlertLevel): AlertContent {
        require(target <= level) { "Cannot raise an alert from $level to $target." }
        return when (target) {
            AlertLevel.TECHNICAL -> this
            AlertLevel.TAP -> copy(level = target, technical = null)
            AlertLevel.GLANCE -> copy(
                level = target,
                harmless = harmless.take(1),
                evidence = emptyList(),
                gates = emptyList(),
                gateIds = emptyList(),
                honestLimit = null,
                technical = null,
            )
        }
    }
}
