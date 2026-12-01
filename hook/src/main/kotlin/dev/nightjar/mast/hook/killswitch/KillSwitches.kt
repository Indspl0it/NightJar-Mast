package dev.nightjar.mast.hook.killswitch

import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSwitches

/**
 * One source of kill switches: every hook off, and the ids of single hooks that are off.
 *
 * @property allOff true when every hook is off.
 * @property offIds the hook ids that are off. Only valid ids, at most [MAX_IDS].
 */
data class KillSwitchSet(val allOff: Boolean, val offIds: Set<String>) {
    companion object {
        /** The most hook ids that one source can switch off. More are dropped. */
        const val MAX_IDS: Int = 256

        /** No hook is off. */
        val NONE: KillSwitchSet = KillSwitchSet(allOff = false, offIds = emptySet())

        /** The valid hook ids of [ids], trimmed, without duplicates, at most [MAX_IDS]. */
        fun idsOf(ids: Iterable<String?>): Set<String> = ids.asSequence()
            .mapNotNull { it?.trim() }
            .filter { HookPlugin.ID_PATTERN.matches(it) }
            .distinct()
            .take(MAX_IDS)
            .toSet()
    }
}

/**
 * The system properties that switch hooks off. Root (for example the bridge) sets them, so they
 * also work when the app cannot reach the process.
 */
object KillSwitchProperties {
    /** `1` switches every hook off. */
    const val DISABLED: String = "persist.nightjar.mast.hook.disabled"

    /**
     * The old list of hook ids that are off, split by commas or spaces. Android cuts a property
     * value at 91 characters, so a long list does not fit. Per-hook properties ([PER_HOOK_PREFIX])
     * replace it. It is still read, so a phone that was set before the change keeps its switches
     * until the boot module moves them.
     */
    const val OFF: String = "persist.nightjar.mast.hook.off"

    /** Prefix of the per-hook property: the property of one hook is this prefix and its id. `1` switches that hook off. */
    const val PER_HOOK_PREFIX: String = "persist.nightjar.mast.hook.off."

    /** The property that switches the hook [hookId] off. */
    fun propertyOf(hookId: String): String = PER_HOOK_PREFIX + hookId

    /** The longest property value that is read. Longer text is cut. */
    const val MAX_VALUE_CHARS: Int = 8 * 1024

    /**
     * The kill switches of the two property values. A value that cannot be read is null and
     * switches nothing off. `1` and `true` switch every hook off.
     */
    fun parse(disabled: String?, off: String?): KillSwitchSet = parse(disabled, off, emptyMap())

    /**
     * Same as the two-value [parse], with the per-hook properties: [perHook] maps a hook id to the
     * value of its property. `1` and `true` switch that hook off.
     */
    fun parse(disabled: String?, off: String?, perHook: Map<String, String?>): KillSwitchSet {
        val all = isOn(disabled)
        val ids = off?.take(MAX_VALUE_CHARS)?.split(',', ' ', '\t', '\n', ';').orEmpty()
        val single = perHook.filterValues { isOn(it) }.keys
        return KillSwitchSet(all, KillSwitchSet.idsOf(ids + single))
    }

    /** True for `1` and `true`. */
    fun isOn(value: String?): Boolean = when (value?.trim()?.lowercase()) {
        "1", "true" -> true
        else -> false
    }
}

/**
 * Joins the two sources of kill switches, the system properties and the app (over binder), and
 * writes the result to the [HookSwitches] that the isolation wrapper reads on every call.
 *
 * A hook is off when either source switches it off. Each source replaces only its own part, so an
 * app push never turns on a hook that a property turned off, and the other way round.
 * Calls are safe from any thread.
 */
class KillSwitchMerger(private val switches: HookSwitches) {
    private val lock = Any()
    private var properties: KillSwitchSet = KillSwitchSet.NONE
    private var app: KillSwitchSet = KillSwitchSet.NONE

    /** Sets the property part. */
    fun onProperties(set: KillSwitchSet) = synchronized(lock) {
        properties = set
        applyLocked()
    }

    /** Sets the app part from a binder push. Bad ids are dropped. */
    fun onApp(allOff: Boolean, offHookIds: Collection<String?>) = synchronized(lock) {
        app = KillSwitchSet(allOff, KillSwitchSet.idsOf(offHookIds))
        applyLocked()
    }

    /** The joined kill switches now. */
    fun current(): KillSwitchSet = synchronized(lock) { joinedLocked() }

    private fun joinedLocked(): KillSwitchSet =
        KillSwitchSet(properties.allOff || app.allOff, properties.offIds + app.offIds)

    private fun applyLocked() {
        val joined = joinedLocked()
        // The ids first: a hook named in both never runs in between, and "all off" covers the rest.
        switches.setOffIds(joined.offIds)
        switches.setAllOff(joined.allOff)
    }
}

/**
 * Reads the kill switch properties each time [poll] is called, and gives each change to the
 * merger. The caller calls it at start and at each event that can change a property. A property that is not set reads as an empty text. A read that fails (null) changes
 * nothing: the switches keep the last values read, so a passing read error never turns a
 * switched-off hook on again.
 *
 * @param readProperty reads one system property: an empty text when it is not set, null when it
 *   cannot be read.
 * @param knownHookIds the ids of the hooks that this process knows. Each one has its own
 *   property, and a property cannot be listed, so only a known id is read.
 */
class KillSwitchPropertyWatcher(
    private val merger: KillSwitchMerger,
    private val readProperty: (String) -> String?,
    private val knownHookIds: () -> Collection<String> = { emptyList() },
) {
    @Volatile
    private var last: KillSwitchSet? = null

    /**
     * Reads the properties of one hook that was just loaded, and switches it off when its property
     * says so. It never switches a hook on: only [poll] does that. It reads one property.
     */
    fun checkHook(hookId: String) {
        try {
            if (!KillSwitchProperties.isOn(read(KillSwitchProperties.propertyOf(hookId)))) return
            val current = last ?: KillSwitchSet.NONE
            if (hookId in current.offIds) return
            val set = current.copy(offIds = current.offIds + hookId)
            merger.onProperties(set)
            // The next poll reads every property again and replaces this value.
            last = set
        } catch (_: Throwable) {
            // The next event reads the properties again.
        }
    }

    /** Reads all properties and applies them when they changed. Never throws. Returns the set in force. */
    fun poll(): KillSwitchSet {
        val disabled = read(KillSwitchProperties.DISABLED)
        val off = read(KillSwitchProperties.OFF)
        if (disabled == null || off == null) return last ?: KillSwitchSet.NONE
        val perHook = HashMap<String, String?>()
        for (id in knownHookIds()) {
            val value = read(KillSwitchProperties.propertyOf(id)) ?: return last ?: KillSwitchSet.NONE
            perHook[id] = value
        }
        val set = try {
            KillSwitchProperties.parse(disabled, off, perHook)
        } catch (_: Throwable) {
            return last ?: KillSwitchSet.NONE
        }
        if (set != last) {
            last = set
            try {
                merger.onProperties(set)
            } catch (_: Throwable) {
                // The switches stay as they were. The next event reads the properties again.
                last = null
            }
        }
        return set
    }

    private fun read(name: String): String? = try {
        readProperty(name)
    } catch (_: Throwable) {
        null
    }
}
