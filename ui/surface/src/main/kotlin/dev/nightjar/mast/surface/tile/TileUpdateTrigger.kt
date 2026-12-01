package dev.nightjar.mast.ui.surface.tile

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Asks the system to bind the tile each time the tile would show something new.
 *
 * The app shell starts it once in the app process with the surface state. It does not poll: it
 * acts only when [states] emits a value that changes the tile. It adds no debounce or wait of its
 * own, and the system binds the tile within a moment.
 *
 * @param request asks the system to bind the tile. The default is [NightJarTileService.requestUpdate].
 */
class TileUpdateTrigger internal constructor(private val request: () -> Unit) {

    /** A trigger that updates the tile of the app with [context]. */
    constructor(context: Context) : this({ NightJarTileService.requestUpdate(context.applicationContext) })

    /**
     * Follows [states] until the flow ends or the caller is cancelled. The first value also asks
     * for an update, so the tile shows the state after the app process starts.
     */
    suspend fun follow(states: Flow<SurfaceProtection>) {
        TileModel.follow(states).collect { request() }
    }

    /** Starts [follow] in [scope]. Cancel the returned job to stop. */
    fun launchIn(scope: CoroutineScope, states: Flow<SurfaceProtection>): Job = scope.launch { follow(states) }
}
