package dev.nightjar.mast.ui.protect.rules

import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.trigger.TriggerKind

/**
 * The sections of the rules screen beyond the places and modem sections of [Route.Rules]. The
 * route keeps the section as text, so these sections need no change to the route model. An
 * unknown section opens the places rules.
 */
object RulesSections {
    /** The schedule editor. */
    const val SCHEDULE: String = "schedule"

    /** The Wi-Fi rules. */
    const val WIFI: String = "wifi"

    /** The rules for a likely attack. */
    const val ATTACK: String = "attack"

    /** The section that edits the rules of [kind]. */
    fun forKind(kind: TriggerKind): String = when (kind) {
        TriggerKind.SCHEDULE -> SCHEDULE
        TriggerKind.WIFI -> WIFI
        TriggerKind.INCIDENT -> ATTACK
        TriggerKind.PLACE, TriggerKind.MANUAL -> Route.Rules.SECTION_PLACES
    }
}
