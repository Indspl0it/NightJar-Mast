package dev.nightjar.mast.alerts.route

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.nightjar.mast.core.api.nav.Route
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** The back stack the shell builds under the opened route. */
enum class RouteBackstack(val wireValue: String) {
    /** Timeline, then Status, then the route. Used by alert notifications. */
    TIMELINE("timeline"),

    /** The route only. */
    NONE("none"),
}

/**
 * The action a notification button or tap stands for. The code is part of the request code,
 * so it never changes once released.
 */
enum class RouteAction(val code: Int) {
    /** The tap on the notification body. */
    OPEN(0),

    /** The "Lock down" button. */
    LOCKDOWN(1),

    /** The default action button of the incident type. */
    DEFAULT_ACTION(2),
}

/**
 * Builds the intents that open a screen of the app from a notification, a widget or a tile.
 *
 * Every intent is explicit: it names the package of the app. It carries the route as JSON.
 * The shell reads the intent with [decodeRoute] and [decodeBackstack], never with its own JSON
 * settings, and opens the route. The intent never changes radio or modem state.
 */
object RouteIntents {
    const val ACTION_OPEN_ROUTE = "dev.nightjar.mast.action.OPEN_ROUTE"
    const val EXTRA_ROUTE = "route"
    const val EXTRA_BACKSTACK = "backstack"

    // Request codes stay below 2^31 while the incident ID is below this span. Larger IDs wrap.
    private const val INCIDENT_SPAN = 100_000_000L
    private const val ACTION_SPAN = 8

    private val json = Json { encodeDefaults = true }

    /** The JSON text that the shell decodes back to [route]. */
    fun encodeRoute(route: Route): String = json.encodeToString(Route.serializer(), route)

    /** Decodes [text] to a route, or null when [text] is not a valid route. */
    fun decodeRoute(text: String?): Route? {
        if (text == null) return null
        return try {
            json.decodeFromString(Route.serializer(), text)
        } catch (ignored: SerializationException) {
            null
        } catch (ignored: IllegalArgumentException) {
            null
        }
    }

    /** Decodes the back stack name, or null when [value] is not a known name. */
    fun decodeBackstack(value: String?): RouteBackstack? =
        RouteBackstack.entries.firstOrNull { it.wireValue == value }

    /** Builds the explicit intent that opens [route] with [backstack] under it. */
    fun open(context: Context, route: Route, backstack: RouteBackstack): Intent =
        Intent(ACTION_OPEN_ROUTE).apply {
            setPackage(context.packageName)
            // Android compares intents without their extras. The identifier keeps the pending
            // intents of two routes apart when their request codes are equal. It sets no data,
            // because the deep links belong to the protected alias of the shell only.
            identifier = encodeRoute(route)
            putExtra(EXTRA_ROUTE, encodeRoute(route))
            putExtra(EXTRA_BACKSTACK, backstack.wireValue)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

    /**
     * Wraps [open] in an immutable pending intent.
     *
     * @param incidentId The incident of the notification, or 0 when the notification has none.
     * @param action The action that this pending intent stands for.
     */
    fun pending(
        context: Context,
        route: Route,
        backstack: RouteBackstack,
        incidentId: Long,
        action: RouteAction,
    ): PendingIntent = PendingIntent.getActivity(
        context,
        requestCode(incidentId, action),
        open(context, route, backstack),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * The request code of one incident and one action. The same pair always gives the same code.
     * Different pairs give different codes while the incident ID is below 100 million.
     */
    fun requestCode(incidentId: Long, action: RouteAction): Int {
        val incident = Math.floorMod(incidentId, INCIDENT_SPAN)
        return (incident * ACTION_SPAN + action.code).toInt()
    }
}
