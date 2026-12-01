package dev.nightjar.mast.alerts.mute

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow

/**
 * Emits when the wall clock or the time zone of the phone changed. These are protected system
 * broadcasts, so another app cannot send them. The mute repository uses it to check the end time
 * of its timed mutes again, instead of a periodic check.
 */
object SystemTimeChanges {

    /** One element for each time change. Cold: the receiver exists while the flow is collected. */
    fun of(context: Context): Flow<Unit> = callbackFlow {
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        awaitClose {
            try {
                app.unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                // The receiver was not registered any more. Nothing to release.
            }
        }
    }.buffer(1, BufferOverflow.DROP_OLDEST)
}
