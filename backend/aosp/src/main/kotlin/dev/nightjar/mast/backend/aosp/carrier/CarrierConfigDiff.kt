package dev.nightjar.mast.backend.aosp.carrier

import nightjar.contract.v1.CarrierMgmtSession
import java.security.MessageDigest

/**
 * Turns carrier configuration values into privacy-safe text and compares two configurations.
 *
 * - A flag becomes "true" or "false". A whole number or a decimal number becomes its decimal text.
 * - Every other value (text, lists, nested values) becomes "h:" and the first [HASH_HEX_CHARS] hex
 *   digits of the SHA-256 of its text, so no name, address, number list or identifier is copied.
 *   A change is still visible, because the hash changes.
 * - A null value is absent ("").
 * - A key that is not 1 to [MAX_KEY_CHARS] characters of letters, digits, `_` and `.` is skipped.
 *   At most [MAX_KEYS] keys are kept, in key order.
 */
internal object CarrierConfigDiff {
    /** The longest key kept. */
    const val MAX_KEY_CHARS: Int = 96

    /** The most keys kept from one configuration. */
    const val MAX_KEYS: Int = 2_048

    /** The most changes in one event. */
    const val MAX_CHANGES: Int = 32

    /** The hex digits kept from a value hash. */
    const val HASH_HEX_CHARS: Int = 16

    private val KEY = Regex("[A-Za-z0-9_.]{1,$MAX_KEY_CHARS}")

    private val VALUE = Regex("|true|false|-?[0-9]{1,20}(\\.[0-9]{1,20})?(E-?[0-9]{1,3})?|h:[0-9a-f]{$HASH_HEX_CHARS}")

    /** True when [key] is a key that a snapshot can hold. */
    fun isValidKey(key: String): Boolean = KEY.matches(key)

    /** True when [value] is a text that [textOf] can make: never a raw text value. */
    fun isValidValue(value: String): Boolean = VALUE.matches(value)

    /**
     * [baseline] with only valid keys and values, bounded, or null when nothing valid is left. A
     * baseline read from storage goes through this, so a changed file cannot bring raw text in.
     */
    fun sanitized(baseline: CarrierConfigBaseline): CarrierConfigBaseline? {
        val values = baseline.values.entries
            .filter { isValidKey(it.key) && isValidValue(it.value) }
            .sortedBy { it.key }
            .take(MAX_KEYS)
            .associate { it.key to it.value }
        return if (values.isEmpty()) null else CarrierConfigBaseline(baseline.carrierId, values)
    }

    /** The privacy-safe text of each usable key of [values], sorted by key and bounded. */
    fun snapshotOf(values: Map<String, Any?>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (key in values.keys.filter { KEY.matches(it) }.sorted().take(MAX_KEYS)) {
            out[key] = textOf(values[key])
        }
        return out
    }

    /**
     * The changes from [before] to [after], sorted by key: keys added, removed or with another
     * value. The first [MAX_CHANGES] are returned with the total count.
     */
    fun diff(before: Map<String, String>, after: Map<String, String>): Pair<List<CarrierMgmtSession.ConfigChange>, Int> {
        val keys = (before.keys + after.keys).toSortedSet()
        val changed = keys.filter { (before[it] ?: "") != (after[it] ?: "") }
        val list = changed.take(MAX_CHANGES).map { key ->
            CarrierMgmtSession.ConfigChange(key = key, before = before[key].orEmpty(), after = after[key].orEmpty())
        }
        return list to changed.size
    }

    /** The privacy-safe text of one value. */
    fun textOf(value: Any?): String = when (value) {
        null -> ""
        is Boolean -> value.toString()
        is Int, is Long, is Short, is Byte -> value.toString()
        is Double -> if (value.isFinite()) value.toString() else hashOf(value.toString())
        is Float -> if (value.isFinite()) value.toString() else hashOf(value.toString())
        is IntArray -> hashOf(value.joinToString(","))
        is LongArray -> hashOf(value.joinToString(","))
        is BooleanArray -> hashOf(value.joinToString(","))
        is DoubleArray -> hashOf(value.joinToString(","))
        is Array<*> -> hashOf(value.joinToString(",") { it.toString() })
        else -> hashOf(value.toString())
    }

    private fun hashOf(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return "h:" + digest.joinToString("") { "%02x".format(it) }.take(HASH_HEX_CHARS)
    }
}
