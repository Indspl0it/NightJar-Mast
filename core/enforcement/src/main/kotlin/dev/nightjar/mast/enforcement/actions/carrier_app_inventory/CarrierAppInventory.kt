package dev.nightjar.mast.enforcement.actions.carrier_app_inventory

import dev.nightjar.mast.enforcement.actions.support.NightJarPackages
import kotlinx.serialization.Serializable

/** Where the carrier privilege of an app comes from. */
enum class PrivilegeSource {
    /** The access rules on the SIM card. */
    SIM_RULES,

    /** The certificate list of the carrier configuration. */
    CARRIER_CONFIG,

    /** The carrier configuration could not be read, so the source is not known. */
    UNKNOWN,
}

/**
 * One app with carrier privileges on one SIM.
 *
 * @property packageName The package name.
 * @property slot The SIM slot.
 * @property certSha256 The first SHA-256 hash of its signing certificates, or null when unknown.
 * @property source Where the privilege comes from.
 * @property newlyPrivileged True when the app did not have the privilege on this SIM at the last
 *   inventory (after a SIM change, an OTA or an app install).
 */
data class CarrierApp(
    val packageName: String,
    val slot: Int,
    val certSha256: String?,
    val source: PrivilegeSource,
    val newlyPrivileged: Boolean,
)

/**
 * The result of one inventory.
 *
 * @property apps The privileged apps, sorted by slot and package name.
 * @property complete False when a check of some package gave no answer: the list can miss apps.
 */
data class CarrierInventory(val apps: List<CarrierApp>, val complete: Boolean) {
    /** The package names that have carrier privileges on any SIM. */
    val packages: Set<String> get() = apps.mapTo(LinkedHashSet()) { it.packageName }
}

/**
 * What the action remembers.
 *
 * @property disabled The packages that NightJar disabled and has not enabled again.
 * @property known The privileged apps of the last inventory, as `package@slot`.
 * @property inventoryKey The subscriptions, build and package list of the last inventory.
 */
@Serializable
data class CarrierAppMemory(
    val disabled: List<String> = emptyList(),
    val known: List<String> = emptyList(),
    val inventoryKey: String? = null,
)

/**
 * The rules of the inventory and the value codec of the action.
 *
 * The journal keeps every value as lower-case hexadecimal bytes, so the canonical value is the
 * UTF-8 text (`none`, or sorted package names joined by commas) written as hex.
 */
object CarrierApps {
    /** The canonical value when NightJar disabled no app: the text `none` as hex. */
    const val NONE: String = "6e6f6e65"

    /** The text of [NONE]. */
    private const val NONE_TEXT: String = "none"

    /** The feature value prefix of a user choice: `disable:<package>,<package>`. */
    const val DISABLE_PREFIX: String = "disable:"

    /** The most packages in one value. */
    const val MAX_PACKAGES: Int = 64

    private const val MAX_PACKAGE_LENGTH: Int = 128
    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    /**
     * True when [name] is a valid package name that Mast may handle. A NightJar package is never
     * one: it is not a candidate, and a value that names it is not valid.
     */
    fun isPackage(name: String): Boolean =
        name.length <= MAX_PACKAGE_LENGTH && PACKAGE.matches(name) && !NightJarPackages.isNightJar(name)

    /** The canonical value of [packages]: sorted names joined by commas, or [NONE], as hex. */
    fun valueOf(packages: Set<String>): String = hexOf(if (packages.isEmpty()) NONE_TEXT else packages.sorted().joinToString(","))

    /** The packages of a canonical [value], or null when it is not valid. */
    fun packagesOf(value: String?): Set<String>? {
        val text = textOf(value) ?: return null
        if (text == NONE_TEXT) return emptySet()
        val names = text.split(',')
        if (names.size > MAX_PACKAGES || names.any { !isPackage(it) }) return null
        val set = names.toSortedSet()
        // The canonical form has no repeats and is sorted.
        if (set.size != names.size || set.joinToString(",") != text) return null
        return set
    }

    /** [text] as lower-case hex of its UTF-8 bytes. */
    private fun hexOf(text: String): String =
        text.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }

    /** The text of a lower-case hex [value], or null when it is not lower-case hex bytes. */
    private fun textOf(value: String?): String? {
        if (value == null || value.isEmpty() || value.length % 2 != 0) return null
        if (value.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        val bytes = ByteArray(value.length / 2) { i -> value.substring(i * 2, i * 2 + 2).toInt(HEX_RADIX).toByte() }
        return String(bytes, Charsets.UTF_8)
    }

    private const val BYTE_MASK: Int = 0xFF
    private const val HEX_RADIX: Int = 16

    /**
     * The canonical value of a feature value:
     * - `off`: no app disabled by NightJar ([NONE]);
     * - `disable:<package>,<package>`: those apps disabled (the user choice from the inventory);
     * - `detect` and every other value: not encoded, so the inventory runs and nothing changes.
     */
    fun encode(featureValue: String): String? = when {
        featureValue == "off" -> NONE
        featureValue.startsWith(DISABLE_PREFIX) -> {
            val names = featureValue.removePrefix(DISABLE_PREFIX).split(',').filter { it.isNotEmpty() }
            if (names.size > MAX_PACKAGES || names.any { !isPackage(it) }) null else valueOf(names.toSet())
        }
        else -> null
    }

    /** The key of an app on a SIM in the memory. */
    fun keyOf(packageName: String, slot: Int): String = "$packageName@$slot"
}
