package dev.nightjar.mast.ui.surface.router

import android.content.Intent
import dev.nightjar.mast.core.api.nav.Route
import kotlinx.serialization.json.Json

/**
 * Builds the open-route intent that the router, the tile and the widget send to the shell.
 *
 * The action, the extra names and the JSON settings are the same as those of the notification
 * intents in the alerts module. A UI module must not depend on that module, so this object
 * repeats the names. Tests pin each name and the JSON form.
 *
 * The intent is scoped to the app package and carries no data, because the deep links belong to
 * the protected alias of the shell only. It never changes radio or modem state.
 */
internal object SurfaceRouteIntents {
    const val ACTION_OPEN_ROUTE: String = "dev.nightjar.mast.action.OPEN_ROUTE"
    const val EXTRA_ROUTE: String = "route"
    const val EXTRA_BACKSTACK: String = "backstack"

    /** The back stack value that opens the route only. Surfaces outside the app use no other. */
    const val BACKSTACK_NONE: String = "none"

    private val json = Json { encodeDefaults = true }

    /** The JSON text of [route], in the form the shell decodes. */
    fun encodeRoute(route: Route): String = json.encodeToString(Route.serializer(), route)

    /** The intent that opens [route] in the app with the package name [packageName]. */
    fun openRoute(packageName: String, route: Route): Intent {
        val encoded = encodeRoute(route)
        return Intent(ACTION_OPEN_ROUTE).apply {
            setPackage(packageName)
            // Android compares intents without their extras. The identifier keeps the pending
            // intents of two routes apart.
            identifier = encoded
            putExtra(EXTRA_ROUTE, encoded)
            putExtra(EXTRA_BACKSTACK, BACKSTACK_NONE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
    }
}
