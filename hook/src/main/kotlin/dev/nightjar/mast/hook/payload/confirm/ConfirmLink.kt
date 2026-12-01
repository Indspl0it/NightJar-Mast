package dev.nightjar.mast.hook.payload.confirm

import java.util.concurrent.atomic.AtomicBoolean

/**
 * The app session that confirm requests go to. The hook channel calls [open] when register()
 * succeeds and [close] when the app connection ends (unbind, refusal or binder death). The broker
 * reads [transport] for each request.
 *
 * A send counts as delivered only when the session was still open before and after the send.
 * The broker registers each request before it sends it, and the owner refuses every held
 * operation that the user did not allow yet after [close]. So a request that races with [close]
 * either fails its send (the broker refuses it) or is already held and is refused with the
 * others. It is never held until the 60 s timeout for an app that is gone.
 *
 * Thread safe. [open] and [close] run on the channel thread. [transport] and its sends run on
 * hooked threads.
 */
class ConfirmLink {
    private class Session(val send: ConfirmTransport) {
        val live = AtomicBoolean(true)
    }

    private val lock = Any()

    @Volatile
    private var session: Session? = null

    /** True while an app session is open. */
    val isOpen: Boolean get() = session != null

    /** Starts a new app session that sends through [send]. An older session ends first. */
    fun open(send: ConfirmTransport) {
        synchronized(lock) {
            session?.live?.set(false)
            session = Session(send)
        }
    }

    /** Ends the current app session. Returns true when a session was open. Safe to call more than once. */
    fun close(): Boolean = synchronized(lock) {
        val ended = session
        session = null
        ended?.live?.set(false)
        ended != null
    }

    /** The transport of the current session, or null when no session is open. */
    fun transport(): ConfirmTransport? {
        val current = session ?: return null
        return ConfirmTransport { confirmId, kind, details ->
            if (!current.live.get()) return@ConfirmTransport false
            val sent = try {
                current.send.send(confirmId, kind, details)
            } catch (_: Throwable) {
                false
            }
            sent && current.live.get()
        }
    }
}
