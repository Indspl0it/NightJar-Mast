package dev.nightjar.mast.alerts.actions

import android.app.PendingIntent
import android.content.Context
import dev.nightjar.mast.alerts.content.IncidentRuleCards
import dev.nightjar.mast.alerts.content.TextRef
import dev.nightjar.mast.alerts.route.RouteAction
import dev.nightjar.mast.alerts.route.RouteBackstack
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.RouteRanges
import dev.nightjar.mast.core.api.nav.SheetRoute
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.LocalDate

/** The kind of notification whose body the user taps. */
enum class AlertTapKind {
    /** A threat alert. */
    LIKELY_ATTACK,

    /** A suspicious alert. */
    WORTH_A_LOOK,

    /** The "back to normal" update of an incident. */
    BACK_TO_NORMAL,

    /** The digest of held alerts for one day. */
    DIGEST,
}

/**
 * Where one tap goes.
 *
 * @property route The screen that opens.
 * @property backstack The back stack that the shell builds under [route].
 * @property action The action code of the pending intent.
 */
data class AlertTarget(
    val route: Route,
    val backstack: RouteBackstack,
    val action: RouteAction,
)

/**
 * One notification action button.
 *
 * @property action The action code of the pending intent: [RouteAction.LOCKDOWN] or
 *   [RouteAction.DEFAULT_ACTION].
 * @property label The button text.
 * @property sheet The sheet that opens. It only opens the sheet: the user confirms there, so no
 *   button changes radio or modem state.
 * @property over The incident screen that the sheet opens over.
 * @property backstack The back stack under [over]: Timeline, then Status.
 */
data class AlertActionButton(
    val action: RouteAction,
    val label: TextRef,
    val sheet: SheetRoute,
    val over: Route.Incident,
    val backstack: RouteBackstack,
) {
    /** The target of the button for [RouteIntents]. */
    val target: AlertTarget get() = AlertTarget(sheet, backstack, action)
}

/**
 * Maps a notification to its tap target and its action buttons.
 *
 * - The body of a threat, suspicious or back to normal notification opens the incident
 *   with Timeline, then Status, below it. The digest opens the timeline of its day.
 * - A threat offers "Lock down SIM n": the Lockdown sheet of the incident's SIM (all SIMs
 *   for a device-wide incident) over the incident. The shell asks for the app lock first when it
 *   is on.
 * - A suspicious offers the action of the incident type's rule card, "Mark untrusted" for a type
 *   that involves a cell: the shield sheet of that feature over the incident. A type without a
 *   protective action offers no button, because the tap already opens the incident.
 * - The text of each button comes from [IncidentRuleCards.primaryAction], the same text that the
 *   Incident screen and the export use.
 * - An info verdict and a back to normal update offer no button.
 *
 * A button never applies anything by itself: it opens a sheet, and the sheet owner applies and
 * records the change after the user confirms.
 */
object AlertActions {

    /** The tap target of a notification of [kind] for [incidentId]. */
    fun tap(kind: AlertTapKind, incidentId: IncidentId): AlertTarget = when (kind) {
        AlertTapKind.LIKELY_ATTACK, AlertTapKind.WORTH_A_LOOK, AlertTapKind.BACK_TO_NORMAL ->
            AlertTarget(Route.Incident(incidentId.value), RouteBackstack.TIMELINE, RouteAction.OPEN)
        AlertTapKind.DIGEST -> AlertTarget(Route.Timeline(), RouteBackstack.NONE, RouteAction.OPEN)
    }

    /** The tap target of the digest for [day]. */
    fun digest(day: LocalDate): AlertTarget =
        AlertTarget(
            Route.Timeline(day = day.toString(), range = RouteRanges.DAY),
            RouteBackstack.NONE,
            RouteAction.OPEN,
        )

    /**
     * The action buttons of an alert of [verdict] for incident [incidentId] of [type] on [sim]. The
     * incident holds the finding [reasons]. A SIM setting incident ([IncidentRuleCards.isSimSettingOnly])
     * has no cell, so it gets no cell button.
     */
    fun buttons(
        verdict: Verdict,
        type: IncidentType,
        incidentId: IncidentId,
        sim: SimSlot,
        reasons: Collection<String> = emptyList(),
    ): List<AlertActionButton> {
        val over = Route.Incident(incidentId.value)
        val simIndex = if (sim.isDevice) null else sim.index
        return when (verdict) {
            Verdict.LIKELY_ATTACK -> listOf(
                AlertActionButton(
                    RouteAction.LOCKDOWN,
                    IncidentRuleCards.primaryAction(type, verdict, sim, reasons).label,
                    Route.LockdownSheet(simIndex),
                    over,
                    RouteBackstack.TIMELINE,
                ),
            )
            Verdict.WORTH_A_LOOK -> {
                val card = IncidentRuleCards.primaryAction(type, verdict, sim, reasons)
                if (card.featureId == IncidentRuleCards.REVIEW_FEATURE) {
                    emptyList()
                } else {
                    listOf(
                        AlertActionButton(
                            RouteAction.DEFAULT_ACTION,
                            card.label,
                            Route.ShieldSheet(card.featureId, simIndex),
                            over,
                            RouteBackstack.TIMELINE,
                        ),
                    )
                }
            }
            Verdict.INFO -> emptyList()
        }
    }

    /** The immutable, explicit pending intent of [target] for incident [incidentId]. */
    fun pending(context: Context, target: AlertTarget, incidentId: IncidentId): PendingIntent =
        RouteIntents.pending(context, target.route, target.backstack, incidentId.value, target.action)
}
