package dev.nightjar.mast.alerts.content

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * The rule card of one incident type: the texts that every alert of that type starts from.
 *
 * @property title the alert title. At most 30 characters in the default language.
 * @property summary the one-line summary. At most 80 characters.
 * @property defaultHarmless the "Can also happen when" line used when no analyzer gives one.
 * @property action the action of a Suspicious alert of this type. See [IncidentRuleCards.primaryAction].
 * @property honestLimit what NightJar cannot see about this type of incident.
 */
data class IncidentRuleCard(
    val title: TextRef,
    val summary: TextRef,
    val defaultHarmless: TextRef,
    val action: AlertAction,
    val honestLimit: TextRef,
)

/** The rule cards of every incident type. */
object IncidentRuleCards {
    /** The feature that opens the Incident screen, for types without a protective action. */
    const val REVIEW_FEATURE: String = "review_incident"

    /** The feature of the "Mark untrusted" action: NightJar avoids the cell while it is marked. */
    const val MARK_UNTRUSTED_FEATURE: String = "avoid_suspect_cell"

    /** The feature of the "Lock down" action of a threat. */
    const val LOCKDOWN_FEATURE: String = "lockdown"

    private const val LOCKDOWN_ALL_LABEL: String = "alert_action_lockdown"
    private const val LOCKDOWN_SIM_LABEL: String = "alert_action_lockdown_sim"

    /**
     * The rule card of [type]. Every type has one. Its action is the one for a Suspicious
     * alert: "Mark untrusted" for a type that involves a cell, "Cancel forwarding" for a changed
     * call forwarding, and "See what happened" for the rest (a SIM command, a modem restart, a
     * phone setting change and a note).
     */
    fun of(type: IncidentType): IncidentRuleCard = when (type) {
        IncidentType.FORCED_2G -> card("forced_2g", MARK_UNTRUSTED_FEATURE)
        IncidentType.ENCRYPTION_OFF -> card("encryption_off", MARK_UNTRUSTED_FEATURE)
        IncidentType.SIM_ID_REQUESTED -> card("sim_id_asked", MARK_UNTRUSTED_FEATURE)
        IncidentType.UNTRUSTED_TOWER -> card("untrusted_tower", MARK_UNTRUSTED_FEATURE)
        IncidentType.LOCKED_OUT -> card("locked_out", MARK_UNTRUSTED_FEATURE)
        IncidentType.LOCATION_REQUESTED -> card("location_asked", MARK_UNTRUSTED_FEATURE)
        // A SIM command comes from the operator through the SIM, not from one cell: no cell to mark.
        IncidentType.SIM_COMMAND -> card("sim_command", REVIEW_FEATURE)
        IncidentType.FORWARDING_CHANGED -> card("forwarding_changed", "forwarding_revert")
        IncidentType.MODEM_CRASHED -> card("modem_crashed", REVIEW_FEATURE)
        IncidentType.SERVICE_DROPPED -> card("service_dropped", MARK_UNTRUSTED_FEATURE)
        IncidentType.DEVICE_INTEGRITY -> card("device_integrity", REVIEW_FEATURE)
        // A move to 3G has no cell to mark by itself: the type has no rule card of the correlator.
        IncidentType.NETWORK_DOWNGRADED -> card("network_downgraded", REVIEW_FEATURE)
    }

    /**
     * The finding reason of a SIM that sends its identity in clear (SUCI null scheme). It is a SIM
     * setting, not an event of a cell.
     */
    const val SUCI_CLEAR_REASON: String = "suci_null_scheme"

    /**
     * True when an incident of [type] holds only the SIM setting finding [SUCI_CLEAR_REASON]. Such an
     * incident is not a request of a cell: it has no request rate and no cell to mark. An incident
     * that also holds any other reason keeps the card of its type, because that reason can be a real
     * identity request.
     */
    fun isSimSettingOnly(type: IncidentType, reasons: Collection<String>): Boolean =
        type == IncidentType.SIM_ID_REQUESTED && reasons.isNotEmpty() && reasons.all { it == SUCI_CLEAR_REASON }

    /**
     * The rule card of an incident of [type] that holds the finding [reasons]. Only a SIM setting
     * incident ([isSimSettingOnly]) has its own card. Every other incident uses [of].
     */
    fun of(type: IncidentType, reasons: Collection<String>): IncidentRuleCard =
        if (isSimSettingOnly(type, reasons)) SIM_SETTING_CARD else of(type)

    /**
     * The one primary action of an alert of [type] and [verdict] on [sim]. The notification button,
     * the Incident screen and the export use this one text.
     *
     * - Threat: "Lock down SIM n", or "Lock down" when [sim] is null or the device.
     * - Suspicious: the action of the rule card of [type]. For a SIM setting incident ([reasons] holds
     *   only [SUCI_CLEAR_REASON]) it is the advice to ask the carrier for a SIM that hides the
     *   identity, with no cell action.
     * - Info: "See what happened". An Info incident offers no change.
     */
    fun primaryAction(
        type: IncidentType,
        verdict: Verdict,
        sim: SimSlot?,
        reasons: Collection<String> = emptyList(),
    ): AlertAction = when (verdict) {
        Verdict.LIKELY_ATTACK -> if (sim == null || sim.isDevice) {
            AlertAction(LOCKDOWN_FEATURE, TextRef(LOCKDOWN_ALL_LABEL))
        } else {
            AlertAction(LOCKDOWN_FEATURE, TextRef(LOCKDOWN_SIM_LABEL, listOf((sim.index + 1).toString())))
        }
        Verdict.WORTH_A_LOOK -> of(type, reasons).action
        Verdict.INFO -> AlertAction(REVIEW_FEATURE, TextRef("alert_action_$REVIEW_FEATURE"))
    }

    /** Every resource key that the rule cards use, for the resource check. */
    fun allKeys(): Set<String> = (IncidentType.entries.map { of(it) } + SIM_SETTING_CARD).flatMap { card ->
        listOf(card.title, card.summary, card.defaultHarmless, card.action.label, card.honestLimit).map { it.key }
    }.toSet() + setOf(LOCKDOWN_ALL_LABEL, LOCKDOWN_SIM_LABEL, "alert_action_$REVIEW_FEATURE")

    /**
     * The card of a SIM setting incident: the SIM sends its identity in clear. The action is the
     * advice to ask the carrier. It has no cell to mark, so its feature is [REVIEW_FEATURE].
     */
    private val SIM_SETTING_CARD = IncidentRuleCard(
        title = TextRef("alert_suci_clear_title"),
        summary = TextRef("alert_suci_clear_summary"),
        defaultHarmless = TextRef("alert_suci_clear_harmless"),
        action = AlertAction(REVIEW_FEATURE, TextRef("alert_action_suci_clear")),
        honestLimit = TextRef("alert_suci_clear_limit"),
    )

    private fun card(name: String, featureId: String) = IncidentRuleCard(
        title = TextRef("alert_${name}_title"),
        summary = TextRef("alert_${name}_summary"),
        defaultHarmless = TextRef("alert_${name}_harmless"),
        action = AlertAction(featureId, TextRef("alert_action_$featureId")),
        honestLimit = TextRef("alert_${name}_limit"),
    )
}
