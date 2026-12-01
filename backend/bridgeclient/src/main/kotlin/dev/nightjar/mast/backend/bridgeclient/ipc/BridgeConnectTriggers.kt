package dev.nightjar.mast.backend.bridgeclient.ipc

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
 * The system events that can bring the bridge back, for [BridgeClient]. The client has no retry
 * timer: while the bridge is down it waits for one of these events or for a call to
 * [BridgeClient.reconnectNow].
 *
 * - The user unlocks the device: the boot module starts the bridge after the boot, and storage
 *   that the client needs is open now.
 * - The screen turns on or the user passes the lock screen: the OEM freezer or the battery
 *   manager can have frozen this process, and the bridge socket can be up again.
 * - Power connects: a phone on charge is a phone that can run the bridge without a battery cost.
 *
 * Every action is a protected system broadcast, so another app cannot send it.
 */
object BridgeConnectTriggers {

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

    /** The protected broadcasts that make a connection attempt worth trying. */
    val ACTIONS: List<String> = listOf(
        Intent.ACTION_USER_UNLOCKED,
        Intent.ACTION_SCREEN_ON,
        Intent.ACTION_USER_PRESENT,
        Intent.ACTION_POWER_CONNECTED,
    )
}
