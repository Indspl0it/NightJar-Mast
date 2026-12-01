package dev.nightjar.mast.recorder.runtime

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
 * The system events that start failed recorder components again, for [RecorderController]. A
 * component that failed waits for one of these events, with no timer:
 * - the user unlocks the device or passes the lock screen, or the screen turns on (the phone is
 *   in use, and storage and services are ready);
 * - power connects (the phone can work at no battery cost).
 *
 * Every action is a protected system broadcast, so another app cannot send it.
 */
object RecorderRestartTriggers {

    /** One element for each event in [ACTIONS]. Cold: the receiver exists while the flow is collected. */
    fun of(context: Context): Flow<Unit> = callbackFlow {
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply { ACTIONS.forEach(::addAction) }
        app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        awaitClose {
            try {
                app.unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                // The receiver was not registered any more. Nothing to release.
            }
        }
    }.buffer(1, BufferOverflow.DROP_OLDEST)

    /** The protected broadcasts that make a restart worth trying. */
    val ACTIONS: List<String> = listOf(
        Intent.ACTION_USER_UNLOCKED,
        Intent.ACTION_SCREEN_ON,
        Intent.ACTION_USER_PRESENT,
        Intent.ACTION_POWER_CONNECTED,
    )
}
