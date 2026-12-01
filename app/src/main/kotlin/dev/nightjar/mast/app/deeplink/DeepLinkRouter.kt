package dev.nightjar.mast.app.deeplink

import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.SheetRoute
import dev.nightjar.mast.core.api.nav.canonical

/** A short note that the shell shows after it opens a plan. */
enum class DeepLinkNotice {
    /** The incident of the entry is deleted: "This incident is no longer stored". */
    INCIDENT_GONE,
}

/**
 * What the shell opens for one entry.
 *
 * @property backStack the screens from the bottom to the top. The last one shows.
 * @property sheet the sheet over the top screen, or null.
 * @property unlockFirst true when the device credential prompt must come before the sheet.
 *   While it is not passed, the shell shows no sheet and applies nothing.
 * @property notice a note to show after the plan opens, or null.
 */
data class DeepLinkPlan(
    val backStack: List<Route>,
    val sheet: SheetRoute? = null,
    val unlockFirst: Boolean = false,
    val notice: DeepLinkNotice? = null,
) {
    /** The screen that shows. */
    val top: Route get() = backStack.last()

    init {
        require(backStack.isNotEmpty()) { "A plan opens at least one screen." }
    }
}

/**
 * The state that a plan depends on. Each value is null when it cannot be read.
 *
 * @property appLockOn the app lock is on.
 * @property incidentStored whether the incident with an ID is still stored.
 */
data class DeepLinkContext(
    val appLockOn: Boolean?,
    val incidentStored: (Long) -> Boolean?,
)

/**
 * Maps each entry to its destination and back stack.
 *
 * | Entry | Opens | Back stack |
 * |---|---|---|
 * | Incident notification tap, "Back to normal", incident link | Incident | Status, Incident |
 * | "Lock down" action | lockdown sheet over Incident | Status, Incident |
 * | Export action of an incident | export sheet over Incident | Status, Incident |
 * | Tile tap / long press | lockdown sheet / Status | Status |
 * | Widget | Status or Sim(sim) | Status / Status, Sim |
 * | Tower link | Cell | Status, Map, Cell |
 *
 * Rules over the table:
 * - A sheet that can change protection asks for the device credential first when the app lock is
 *   on, or when its state cannot be read.
 * - A deleted incident opens Timeline with [DeepLinkNotice.INCIDENT_GONE]. When the store cannot
 *   tell, the incident screen opens and shows its own state.
 */
object DeepLinkRouter {
    fun plan(entry: DeepLinkEntry, context: DeepLinkContext): DeepLinkPlan {
        val lockFirst = context.appLockOn != false
        return when (entry) {
            is DeepLinkEntry.Incident -> incident(entry.incidentId, context)
            is DeepLinkEntry.LockdownAction -> incident(entry.incidentId, context)
                .copy(sheet = Route.LockdownSheet(entry.sim), unlockFirst = lockFirst)
            DeepLinkEntry.TileTap -> DeepLinkPlan(listOf(Route.Status), sheet = Route.LockdownSheet(), unlockFirst = lockFirst)
            DeepLinkEntry.TileLongPress -> DeepLinkPlan(listOf(Route.Status))
            is DeepLinkEntry.Widget -> DeepLinkPlan(listOfNotNull(Route.Status, entry.sim?.let { Route.Sim(it) }))
            is DeepLinkEntry.Tower -> DeepLinkPlan(listOf(Route.Status, Route.Map(), Route.Tower(entry.cellKey).canonical()))
            is DeepLinkEntry.Link -> link(entry.route, lockFirst, context)
        }
    }

    private fun incident(id: Long, context: DeepLinkContext): DeepLinkPlan {
        val stored = try {
            context.incidentStored(id)
        } catch (@Suppress("TooGenericExceptionCaught") ignored: Exception) {
            null
        }
        return if (stored == false) {
            DeepLinkPlan(listOf(Route.Status, Route.Timeline()), notice = DeepLinkNotice.INCIDENT_GONE)
        } else {
            // The back button of an incident goes to Status, where the notification came from.
            DeepLinkPlan(listOf(Route.Status, Route.Incident(id)))
        }
    }

    private fun link(route: Route, lockFirst: Boolean, context: DeepLinkContext): DeepLinkPlan = when (route) {
        is Route.LockdownSheet -> DeepLinkPlan(listOf(Route.Status), sheet = route, unlockFirst = lockFirst)
        // An action of an incident notification opens its sheet over the incident.
        is Route.ExportSheet -> route.incidentId?.takeIf { it > 0 }
            ?.let { id ->
                val plan = incident(id, context)
                // A deleted incident has nothing to export: only its note shows.
                if (plan.notice != null) plan else plan.copy(sheet = route)
            }
            ?: DeepLinkPlan(listOf(Route.Status), sheet = route)
        Route.Protect -> DeepLinkPlan(listOf(Route.Protect))
        Route.Status -> DeepLinkPlan(listOf(Route.Status))
        // A sheet without its own row opens over Status, as the lockdown sheet does.
        is SheetRoute -> DeepLinkPlan(listOf(Route.Status), sheet = route)
        // Any other screen opens over Status.
        else -> DeepLinkPlan(listOf(Route.Status, route))
    }
}
