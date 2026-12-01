package dev.nightjar.mast.hook.core

import nightjar.contract.v1.PolicySnapshot

/**
 * The class, method and device facts that one plug-in takes from the device profile, read from its
 * policy entry. No phone model, firmware class or method name is built into a plug-in: the app
 * reads the profile of this phone and sends the items of the plug-in as parameters of its policy
 * entry. An unknown phone gets the generic profile, which names nothing, and the plug-in then
 * reports that the profile names no target.
 *
 * Wire form: the parameter `<item>` of the entry with the plug-in id holds the values of the
 * profile item, joined with [SEPARATOR]. A target value is `Class#method`; a class value has no `#`.
 *
 * Thread safe. [apply] runs on the binder thread that delivers the snapshot and only swaps a map.
 */
class HookTargetData(private val hookId: String) {
    @Volatile
    private var items: Map<String, List<String>> = emptyMap()

    /** True once a snapshot with an entry for this plug-in arrived. */
    @Volatile
    var received: Boolean = false
        private set

    /** Takes the items of this plug-in from [snapshot]. A snapshot without an entry changes nothing. */
    fun apply(snapshot: PolicySnapshot) {
        val entry = snapshot.hooks.firstOrNull { it.hook_id == hookId } ?: return
        items = entry.params.asSequence()
            .map { it.key to split(it.value_) }
            .filter { it.second.isNotEmpty() }
            .take(MAX_ITEMS)
            .toMap()
        received = true
    }

    /** The values of [item] in profile order, or an empty list. */
    fun values(item: String): List<String> = items[item].orEmpty()

    /** The first value of [item], or null. */
    fun first(item: String): String? = items[item]?.firstOrNull()

    /** True when the profile sets [item] to `true`. */
    fun flag(item: String): Boolean = first(item).equals("true", ignoreCase = true)

    companion object {
        /** Joins the values of one item on the wire. No class or method name has this character. */
        const val SEPARATOR: Char = '|'

        /** Most items and values that one plug-in takes. */
        const val MAX_ITEMS: Int = 32
        const val MAX_VALUES: Int = 16
        const val MAX_VALUE_CHARS: Int = 256

        /** Splits one wire value into at most [MAX_VALUES] non-blank values of at most [MAX_VALUE_CHARS] characters. */
        fun split(wire: String): List<String> = wire.split(SEPARATOR)
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.length <= MAX_VALUE_CHARS }
            .take(MAX_VALUES)

        /** Joins [values] for the wire. */
        fun join(values: List<String>): String = values.joinToString(SEPARATOR.toString())

        /** The class and method of a `Class#method` value. The method is null for a plain class name. */
        fun parseTarget(value: String): Pair<String, String?> {
            val at = value.indexOf('#')
            return if (at < 0) value to null else value.substring(0, at) to value.substring(at + 1).ifEmpty { null }
        }
    }
}
