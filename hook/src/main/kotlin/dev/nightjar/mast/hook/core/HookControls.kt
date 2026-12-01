package dev.nightjar.mast.hook.core

/**
 * Kill switches the wrapper reads on every call. A switched-off hook is pure pass-through: its
 * callbacks do not run. The kill-switch reader (system properties and the app over binder) sets
 * these values. Reads are lock-free.
 */
class HookSwitches {
    @Volatile
    private var allOff: Boolean = false

    @Volatile
    private var offIds: Set<String> = emptySet()

    /**
     * Called after a switch changed. It must return fast and hand the work to another thread. The
     * health reporter uses it to send the new state at once.
     */
    @Volatile
    var onChange: (() -> Unit)? = null

    fun isOff(hookId: String): Boolean = allOff || hookId in offIds

    /** Switches every hook off (true) or back to the per-id list (false). */
    fun setAllOff(off: Boolean) {
        val changed = allOff != off
        allOff = off
        if (changed) notifyChange()
    }

    /** Replaces the list of switched-off hook ids. Blank entries are ignored. */
    fun setOffIds(ids: Collection<String>) {
        val next = ids.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val changed = next != offIds
        offIds = next
        if (changed) notifyChange()
    }

    private fun notifyChange() {
        try {
            onChange?.invoke()
        } catch (_: Throwable) {
            // A listener never breaks a switch.
        }
    }
}
