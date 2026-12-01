package dev.nightjar.mast.ui.surface.router

import dev.nightjar.mast.core.api.nav.Route

/**
 * Decides which route an intent that reaches [SurfaceRouterActivity] opens.
 *
 * The router reads only the action and checks that the intent has no data. It never reads the
 * extras, because the sender controls them. Deep links are not accepted here: the protected
 * alias of the shell handles them.
 */
internal object SurfaceRouter {
    /** The action that the system sends on a long press of the quick settings tile. */
    const val ACTION_QS_TILE_PREFERENCES: String = "android.service.quicksettings.action.QS_TILE_PREFERENCES"

    /** The longest action the router compares. A longer action is rejected before the compare. */
    const val MAX_ACTION_LENGTH: Int = 128

    /**
     * The route for an intent with [action] and [dataString], or null when the router must
     * ignore the intent.
     */
    fun routeFor(action: String?, dataString: String?): Route? {
        if (action.isNullOrEmpty() || action.length > MAX_ACTION_LENGTH) return null
        if (dataString != null) return null
        return when (action) {
            ACTION_QS_TILE_PREFERENCES -> Route.Status
            else -> null
        }
    }
}
