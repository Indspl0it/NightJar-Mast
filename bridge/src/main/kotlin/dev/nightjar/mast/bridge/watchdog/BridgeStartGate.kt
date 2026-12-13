package dev.nightjar.mast.bridge.watchdog

/**
 * Holds the first connection of an app process until the start-up check of the bridge binary has
 * ended, so no client ever connects to an old bridge that the check then replaces.
 *
 * The gate opens once and stays open. It opens when the check ends with any result
 * ([BridgeWatchdog.checkBeforeConnect]), and when the launcher has started a new bridge (the
 * launcher then waits for the client to connect to it). Nothing closes it again: a later bridge
 * restart in the same process is the watchdog's normal path.
 *
 * Event-driven: a waiter is called on the thread that opens the gate, never by a timer. No
 * callback runs under the lock.
 */
public class BridgeStartGate private constructor(initiallyOpen: Boolean) {
    private val lock = Any()
    private var open = initiallyOpen
    private val waiting = LinkedHashSet<Waiter>()

    public constructor() : this(false)

    /** True when the gate is open. */
    public val isOpen: Boolean get() = synchronized(lock) { open }

    /** Opens the gate and runs every waiting action once. A second call does nothing. */
    public fun open() {
        val run = synchronized(lock) {
            if (open) return
            open = true
            waiting.toList().also { waiting.clear() }
        }
        for (waiter in run) runCatching { waiter.action() }
    }

    /**
     * Runs [action] once when the gate is open: at once on this thread when it is open now, else on
     * the thread that opens it. Returns a cancel function, which removes an action that has not run.
     */
    public fun whenOpen(action: () -> Unit): () -> Unit {
        val waiter = Waiter(action)
        val runNow = synchronized(lock) {
            if (!open) waiting.add(waiter)
            open
        }
        if (runNow) action()
        return { synchronized(lock) { waiting.remove(waiter) } }
    }

    private class Waiter(val action: () -> Unit)

    public companion object {
        /** A gate that is open from the start: nothing waits. */
        public fun opened(): BridgeStartGate = BridgeStartGate(true)
    }
}
