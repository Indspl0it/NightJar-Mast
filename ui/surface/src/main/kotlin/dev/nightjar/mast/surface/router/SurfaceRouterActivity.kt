package dev.nightjar.mast.ui.surface.router

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import dev.nightjar.mast.core.api.security.NjLog

/**
 * An activity without UI that turns a system request into an open-route intent for the shell.
 *
 * - The only request it accepts is the long press of the quick settings tile. It opens Status.
 * - The manifest requires the quick settings tile permission. Only the system UI holds it, so
 *   another app cannot start this activity.
 * - It reads the intent once, on the first create. A recreated activity forwards nothing.
 * - It forwards at most one intent and then finishes. It never stays in recents.
 * - It logs no part of the incoming intent.
 */
class SurfaceRouterActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) forward(intent)
        finish()
    }

    private fun forward(incoming: Intent?) {
        val route = SurfaceRouter.routeFor(incoming?.action, incoming?.dataString)
        if (route == null) {
            NjLog.w(TAG, "Ignored an intent that is not a tile preferences request.")
            return
        }
        try {
            startActivity(SurfaceRouteIntents.openRoute(packageName, route))
        } catch (ignored: ActivityNotFoundException) {
            NjLog.w(TAG, "No activity of the app opens routes.")
        } catch (ignored: SecurityException) {
            NjLog.w(TAG, "The app shell refused the open route request.")
        }
    }

    private companion object {
        const val TAG = "NjSurfaceRouter"
    }
}
