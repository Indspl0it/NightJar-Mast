package dev.nightjar.mast.dal.registry.probe.draft

import dev.nightjar.mast.dal.registry.probe.checks.Evidence

/**
 * One HAL entry of the vendor interface manifest (VINTF).
 *
 * @property name The HAL package, for example `vendor.qti.hardware.radio.qcrilhook`.
 * @property interfaces The interface names with their instances, for example `IQtiOemHook/oemhook0`.
 */
data class VintfHal(val name: String, val interfaces: List<String>)

/**
 * The OEM radio interface surface of the phone.
 *
 * @property rilServices Vendor radio services: binder service names and VINTF HAL names that belong
 *   to a vendor and name the radio or the RIL. Sorted, unique.
 * @property oemHookInterfaces OEM hook interfaces: binder interfaces and VINTF interfaces whose name
 *   names an OEM hook or a telephony extension. Sorted, unique.
 * @property serviceListRead True when the binder service list answered.
 * @property vintfRead True when the VINTF manifest answered.
 * @property dropped Names left out: not plain text, too long, a long digit run, or over the limit.
 */
data class OemRilSurface(
    val rilServices: List<String>,
    val oemHookInterfaces: List<String>,
    val serviceListRead: Boolean,
    val vintfRead: Boolean,
    val dropped: Int,
)

/**
 * Finds the vendor RIL services and OEM hook interfaces in the output of `service list` and in the
 * VINTF HAL entries. Pure and never throws.
 */
object OemRilScanner {
    const val MAX_NAMES: Int = 64
    const val MAX_NAME_CHARS: Int = 160
    const val MAX_LINES: Int = 2_048

    private val RADIO_WORDS = listOf("radio", "ril", "telephony")
    private val HOOK_WORDS = listOf("oemhook", "qcrilhook", "rilhook", "exttelephony", "extphone", "oemril")

    /**
     * Scans [serviceListLines] (the lines of `service list`, null when it did not answer) and
     * [vintfHals] (null when the manifest did not answer).
     */
    fun scan(serviceListLines: List<String>?, vintfHals: List<VintfHal>?): OemRilSurface {
        val ril = sortedSetOf<String>()
        val hooks = sortedSetOf<String>()
        var dropped = 0

        fun keep(target: MutableSet<String>, raw: String) {
            val name = raw.trim()
            if (!isPlainName(name)) {
                dropped++
                return
            }
            if (name in target) return
            if (target.size >= MAX_NAMES) {
                dropped++
                return
            }
            target.add(name)
        }

        serviceListLines?.take(MAX_LINES)?.forEach { line ->
            val parsed = parseServiceLine(line) ?: return@forEach
            val (service, iface) = parsed
            if (isVendorRadio(service) || (iface != null && isVendorRadio(iface))) keep(ril, service)
            if (iface != null && isHook(iface)) keep(hooks, iface)
            if (isHook(service)) keep(hooks, service)
        }
        if (serviceListLines != null && serviceListLines.size > MAX_LINES) dropped += serviceListLines.size - MAX_LINES

        vintfHals?.forEach { hal ->
            if (isVendorRadio(hal.name)) keep(ril, hal.name)
            val halIsHook = isHook(hal.name)
            hal.interfaces.forEach { iface ->
                if (halIsHook || isHook(iface)) keep(hooks, "${hal.name}::$iface")
            }
        }

        return OemRilSurface(
            rilServices = ril.toList(),
            oemHookInterfaces = hooks.toList(),
            serviceListRead = serviceListLines != null,
            vintfRead = vintfHals != null,
            dropped = dropped,
        )
    }

    /**
     * Parses one `service list` line, for example `12\tphone: [com.android.internal.telephony.ITelephony]`.
     * Returns the service name and the interface (null when the brackets are empty), or null for a
     * line that is not a service entry.
     */
    fun parseServiceLine(line: String): Pair<String, String?>? {
        if (line.length > MAX_NAME_CHARS * 3) return null
        val trimmed = line.trim()
        val colon = trimmed.indexOf(':')
        if (colon <= 0) return null
        val head = trimmed.substring(0, colon).trim()
        // The head is "<index><whitespace><name>".
        val name = head.substringAfter('\t', head.substringAfter(' ', head)).trim()
        // The header line "Found N services:" and any other line with a space in the name is not an entry.
        if (name.isEmpty() || name.any { it.isWhitespace() } || name.all { it.isDigit() }) return null
        val rest = trimmed.substring(colon + 1).trim()
        val iface = if (rest.startsWith("[") && rest.endsWith("]")) rest.substring(1, rest.length - 1).trim() else ""
        return name to iface.ifEmpty { null }
    }

    private fun isVendorRadio(name: String): Boolean {
        val lower = name.lowercase()
        val vendor = lower.startsWith("vendor.") || lower.startsWith("vendor/")
        return vendor && RADIO_WORDS.any { lower.contains(it) }
    }

    private fun isHook(name: String): Boolean {
        val lower = name.lowercase()
        return HOOK_WORDS.any { lower.contains(it) }
    }

    /** Visible ASCII without spaces, at most [MAX_NAME_CHARS], and no long digit run. */
    private fun isPlainName(name: String): Boolean = name.length in 1..MAX_NAME_CHARS &&
        name.all { it in '!'..'~' } &&
        Evidence.maskDigitRuns(name) == name
}
