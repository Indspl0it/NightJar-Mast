package dev.nightjar.mast.ui.status.vm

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
 * Emits when the date, the time or the time zone of the phone changes: at midnight, when the user
 * or the network sets the clock, when the zone changes, and at each minute tick. These are
 * protected system broadcasts, so another app cannot send them. The receiver exists only while the
 * Status screen state is collected. The Status screen uses it to learn about a new day and to move
 * "checked N min ago", instead of a timer of its own.
 */
internal object DateChanges {

    /** One element for each change. Cold: the receiver exists while the flow is collected. */
    fun of(context: Context): Flow<Unit> = callbackFlow {
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            // The minute tick lets "checked N min ago" move while the screen is open.
            addAction(Intent.ACTION_TIME_TICK)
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
