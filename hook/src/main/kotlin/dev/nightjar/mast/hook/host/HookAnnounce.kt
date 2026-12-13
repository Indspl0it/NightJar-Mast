package dev.nightjar.mast.hook.host

import android.content.Context
import android.content.Intent
import dev.nightjar.mast.hook.payload.ipc.SinkRelayRules

/**
 * Tells the hooks that the app process started.
 *
 * The hooked processes have no timer. They link to the app on events, and this is the event that
 * re-links them after the app restarted or was killed: the app sends one broadcast to the system
 * server. The system server checks that the sender is the app, links to it again, and grants the
 * app's sink to every hooked process: those that asked and every installed hooked system package,
 * also those that cannot see the app themselves. Each grant links that process again.
 */
object HookAnnounce {
    /**
     * Sends the announce once. Call it at app start. Returns false when the broadcast could not be
     * sent. Never throws.
     */
    fun send(context: Context): Boolean = try {
        context.sendBroadcast(
            Intent(SinkRelayRules.ANNOUNCE_ACTION).setPackage(SinkRelayRules.SYSTEM_PACKAGE),
            null,
            SinkRelayRules.shareIdentity(),
        )
        true
    } catch (_: Throwable) {
        false
    }
}
