package dev.nightjar.mast.app.wiring.research

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate

/** One element at each minute change of the clock (the system time tick). Cold: the receiver lives while collected. */
internal object MinuteTicks {
    fun of(context: Context): Flow<Unit> = callbackFlow {
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                trySend(Unit)
            }
        }
        app.registerReceiver(receiver, IntentFilter(Intent.ACTION_TIME_TICK))
        awaitClose {
            try {
                app.unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                // Not registered any more. Nothing to release.
            }
        }
    }.conflate()
}
