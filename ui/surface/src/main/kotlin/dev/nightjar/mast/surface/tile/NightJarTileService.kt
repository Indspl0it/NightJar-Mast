package dev.nightjar.mast.ui.surface.tile

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.ui.surface.router.SurfaceRouteIntents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The quick settings tile. It is an active tile: the system binds it only when the app asks
 * through [requestUpdate], or while the quick settings panel is open. It never polls.
 *
 * - Label "NightJar". The subtitle shows the level and tier, "Lockdown on" or
 *   "Monitoring off". The icon shape follows the Status verdict. The tile is active
 *   while monitoring is on.
 * - A tap opens the lockdown sheet. On a locked device the tap asks for the unlock first. The app shell asks for the app lock when it opens the route.
 * - A long press opens Status through the tile preferences request of the router activity.
 * - When the app gives no state, the tile shows the "not known" form and a tap opens Status.
 *
 * The tile reads state only. It never changes radio or modem state.
 */
class NightJarTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listening: Job? = null

    /** The last model shown. A tap acts on it. It starts as the "not known" model. */
    private var model: TileModel = TileModel.UNKNOWN

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        // The tile is seen now: the state is worked out again from the clock.
        surfaceSeen(this)
        val states = surfaceStates(this)
        if (states == null) {
            show(TileModel.UNKNOWN)
            return
        }
        listening = scope.launch {
            TileModel.follow(states).collect { show(it) }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            // The route is read when the unlock is done.
            unlockAndRun { open(model.tapRoute) }
        } else {
            open(model.tapRoute)
        }
    }

    private fun show(next: TileModel) {
        model = next
        val tile = qsTile ?: return
        tile.label = TileText.label(resources)
        tile.subtitle = TileText.subtitle(resources, next.subtitle)
        tile.icon = Icon.createWithResource(this, TileText.iconRes(next.icon))
        tile.state = if (next.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.stateDescription = TileText.word(resources, next)
        tile.contentDescription = TileText.contentDescription(resources, next)
        tile.updateTile()
    }

    private fun open(route: Route) {
        val open = PendingIntent.getActivity(
            this,
            tileRequestCode(route),
            SurfaceRouteIntents.openRoute(packageName, route),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        try {
            startActivityAndCollapse(open)
        } catch (e: IllegalStateException) {
            NjLog.w(TAG, "The system refused to open the route from the tile.", e)
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The system refused to open the route from the tile.", e)
        }
    }

    companion object {
        private const val TAG = "NjTile"

        /**
         * Asks the system to bind the tile, so it shows the new state. The system binds it within
         * a moment. Returns false when the system refused the request.
         */
        fun requestUpdate(context: Context): Boolean = try {
            requestListeningState(context, ComponentName(context, NightJarTileService::class.java))
            true
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The system does not know the tile.", e)
            false
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The system refused the tile update request.", e)
            false
        }
    }
}
