@file:Suppress("DEPRECATION")

package dev.nightjar.mast.core.api.nav

import dev.nightjar.mast.core.api.model.CellKeys
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * Maps a route to the route that now shows the same thing.
 *
 * The redesign renamed or merged some screens. The old routes stay in [Route] so that old deep
 * links, notification intents and saved navigation state still open. The shell calls this function
 * before it navigates, so that no screen has to handle an old route.
 *
 * | Old route | Canonical route |
 * |---|---|
 * | [Route.Week] | [Route.Timeline] with the 7-day range that ends 6 days after the week start |
 * | [Route.Evidence] | [Route.Incident] |
 * | [Route.Tower] | [Route.Cell] |
 * | [Route.Radio] | [Route.Sim] |
 * | [Route.Health] | [Route.Monitoring] |
 *
 * Every other route maps to itself. A [Route.Rules] with the modem section maps to itself: the
 * section stays valid until the Protect screen has taken over the modem settings.
 *
 * The function is total: a legacy route with a value that the new route refuses (for example a
 * tower with a cell key that is not canonical) maps to the nearest screen that holds the list, and
 * does not throw.
 *
 * @return The canonical route. Never an old route.
 * @since apiLevel 1
 */
public fun Route.canonical(): Route = when (this) {
    is Route.Week -> Route.Timeline(day = weekStart?.let(::endOfWeek), range = RouteRanges.WEEK)
    is Route.Evidence -> if (incidentId > 0) Route.Incident(incidentId) else Route.Timeline()
    is Route.Tower -> if (CellKeys.isValid(cellKey)) Route.Cell(cellKey) else Route.Map()
    is Route.Radio -> Route.Sim(simSlot)
    Route.Health -> Route.Monitoring
    else -> this
}

/**
 * True when this route is an old route that [canonical] maps to another route.
 *
 * @since apiLevel 1
 */
public val Route.isLegacy: Boolean
    get() = canonical() != this

private const val DAYS_AFTER_WEEK_START: Long = 6

private fun endOfWeek(weekStart: String): String? = try {
    LocalDate.parse(weekStart).plusDays(DAYS_AFTER_WEEK_START).toString()
} catch (ignored: DateTimeParseException) {
    null
}
