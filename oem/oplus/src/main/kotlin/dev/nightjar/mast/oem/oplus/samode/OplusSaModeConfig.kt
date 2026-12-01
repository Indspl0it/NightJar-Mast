package dev.nightjar.mast.oem.oplus.samode

import dev.nightjar.mast.oem.oplus.ext.OplusProfileItems

/**
 * How to reach the OPLUS 5G mode service of one phone build. All values come from the device
 * profile (`oem.oplus.sa_mode` and `oem.oplus.sa_mode_service`), so another OPLUS build needs only
 * its own profile.
 *
 * The service is a binder service of the phone process. It has a setter that takes a SIM slot and a
 * 5G mode, and a getter that asks the modem for the mode of a slot. The getter checks the phone
 * permission of the caller package, so it must run as a uid that has a package: [readerUid] (the
 * phone uid on the reference phone). The setter runs as root.
 *
 * @property service the binder service name, for example `oplus_telephony_ext`.
 * @property getCode the transaction code of the getter (slot in, mode out).
 * @property setCode the transaction code of the setter (slot and mode in, true out).
 * @property readerUid the uid that runs the getter.
 * @property onMode the 5G mode that the feature enforces.
 * @property maxMode the highest valid mode number. Valid modes are 0 to [maxMode].
 * @property reapplyDelaySeconds the time after a modem restart at which the app checks the mode
 *   again. The phone process puts back its user mode some time after the modem runs again, so a
 *   check at once can come too early. 0 means no extra check.
 */
data class OplusSaModeConfig(
    val service: String,
    val getCode: Int,
    val setCode: Int,
    val readerUid: Int,
    val onMode: Int,
    val maxMode: Int,
    val reapplyDelaySeconds: Int = 0,
) {
    init {
        require(SERVICE.matches(service)) { "Not a valid service name." }
        require(getCode in 1..MAX_CODE && setCode in 1..MAX_CODE) { "Not a valid transaction code." }
        require(readerUid in 0..MAX_UID) { "Not a valid uid." }
        require(maxMode in 0..MAX_MODE && onMode in 0..maxMode) { "Not a valid mode." }
        require(reapplyDelaySeconds in 0..MAX_DELAY_S) { "Not a valid delay." }
    }

    /** True when [mode] is a valid 5G mode of this build. */
    fun isMode(mode: Int): Boolean = mode in 0..maxMode

    /**
     * The command that reads the mode of [slot]. It prints the `service call` result. It must run
     * as [readerUid]; the root shell does the uid switch.
     */
    fun readCommand(slot: Int): String {
        require(slot in 0..MAX_SLOT) { "Not a valid slot." }
        return "service call $service $getCode i32 $slot"
    }

    /** The root script that sets [mode] on [slot]. It prints the `service call` result. */
    fun writeScript(slot: Int, mode: Int): String {
        require(slot in 0..MAX_SLOT) { "Not a valid slot." }
        require(isMode(mode)) { "Not a valid mode." }
        return "service call $service $setCode i32 $slot i32 $mode\n"
    }

    companion object {
        /** The profile item with the numbers ([fromProfile]). */
        const val PROFILE_ITEM: String = "sa_mode"

        /** The profile item with the service name, a list of one text. */
        const val PROFILE_SERVICE_ITEM: String = "sa_mode_service"

        /** The highest SIM slot index. */
        const val MAX_SLOT: Int = 3

        private const val MAX_CODE = 16_777_215
        private const val MAX_UID = 99_999
        private const val MAX_MODE = 15
        private const val MAX_DELAY_S = 3_600

        private val SERVICE = Regex("^[A-Za-z][A-Za-z0-9_.]{0,63}$")

        /** The configuration of the profile whose OPLUS items are [items], or null. See [fromProfile]. */
        fun from(items: OplusProfileItems?): OplusSaModeConfig? =
            items?.let { fromProfile(it.ids(PROFILE_ITEM), it.texts(PROFILE_SERVICE_ITEM)) }

        /**
         * The configuration of a profile: [ids] is the `sa_mode` object (`get_code`, `set_code`,
         * `reader_uid`, `on_mode`, `max_mode`, optional `reapply_delay_s`) and [service] the
         * `sa_mode_service` list. Returns null when an item is missing or not valid: the phone then
         * has no 5G mode control.
         */
        fun fromProfile(ids: Map<String, Long>?, service: List<String>?): OplusSaModeConfig? {
            if (ids == null) return null
            val name = service?.singleOrNull() ?: return null
            fun int(key: String): Int? = ids[key]?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
            return try {
                OplusSaModeConfig(
                    service = name,
                    getCode = int("get_code") ?: return null,
                    setCode = int("set_code") ?: return null,
                    readerUid = int("reader_uid") ?: return null,
                    onMode = int("on_mode") ?: return null,
                    maxMode = int("max_mode") ?: return null,
                    reapplyDelaySeconds = if ("reapply_delay_s" in ids) int("reapply_delay_s") ?: return null else 0,
                )
            } catch (e: IllegalArgumentException) {
                null
            }
        }

        private val RESULT = Regex("Parcel\\(\\s*([0-9a-fA-F]{8})\\s+([0-9a-fA-F]{8})")

        /**
         * The int that a `service call` printed in [output], or null when the call threw (a status
         * word other than 0), printed no result or printed something else.
         */
        fun resultOf(output: String): Int? {
            val match = RESULT.find(output) ?: return null
            val status = match.groupValues[1].toLongOrNull(HEX) ?: return null
            if (status != 0L) return null
            return match.groupValues[2].toLongOrNull(HEX)?.toInt()
        }

        private const val HEX = 16
    }
}
