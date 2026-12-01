package dev.nightjar.mast.app.wiring.surface

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.merge
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The moments when a person can see the tile or the widget: the screen turns on, the user unlocks
 * the phone, the tile starts to listen, the widget updates. At each one the protection state is
 * worked out again from the clock, so an incident that is now older than 24 hours leaves the
 * verdict. No timer asks for it. It emits nothing while nobody can see the surface.
 */
@Singleton
class SurfaceSeen @Inject constructor() {
    private val signal = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The tile started to listen or the widget updates: a person can see the surface now. */
    fun seen() {
        signal.tryEmit(Unit)
    }

    /** One element at each moment of [seen], and at each screen-on and user-present broadcast. */
    fun events(context: Context): Flow<Unit> = merge(signal, screenEvents(context)).conflate()

    private fun screenEvents(context: Context): Flow<Unit> = callbackFlow {
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val registered = try {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            true
        } catch (_: RuntimeException) {
            false
        }
        awaitClose {
            if (registered) {
                try {
                    app.unregisterReceiver(receiver)
                } catch (_: IllegalArgumentException) {
                    // The receiver was not registered any more. Nothing to release.
                }
            }
        }
    }.conflate()
}
