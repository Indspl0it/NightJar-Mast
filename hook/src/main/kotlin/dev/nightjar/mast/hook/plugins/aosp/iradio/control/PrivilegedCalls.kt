package dev.nightjar.mast.hook.plugins.aosp.iradio.control

/** The result of one privileged radio policy call. */
sealed interface PrivilegedResult {
    /** Applied and read back. [prior] and [now] are the values before and after, for the journal. */
    data class Applied(val prior: String, val now: String) : PrivilegedResult

    /** Refused before any call: a bad input. */
    data class Refused(val reason: String) : PrivilegedResult

    /** This phone does not support it. Nothing changed. */
    data class Unsupported(val reason: String) : PrivilegedResult

    /** The call failed or the read-back does not match. [prior] is the value before, when known. */
    data class Failed(val reason: String, val prior: String?) : PrivilegedResult
}

/**
 * The "enable 2G" mask of one SIM slot as the phone process holds it.
 *
 * @property subId the active subscription ID of the slot now (not the slot index).
 * @property mask the mask that the phone object of the slot holds, read from the phone object
 *   itself; the mask through the TelephonyManager of [subId] when the phone object cannot be read.
 * @property loaded true when the phone object has loaded the allowed network types of the SIM from
 *   its subscription database, false while it has not (its mask is then a default, not the SIM's
 *   value), null when this Android build does not show it.
 */
data class Allowed2gRead(val subId: Int, val mask: Long, val loaded: Boolean?)

/** The answer of [PrivilegedCalls.readAllowed2G]. */
sealed interface Allowed2gReadResult {
    data class Read(val value: Allowed2gRead) : Allowed2gReadResult

    /** This build has no such call. */
    data class Unsupported(val reason: String) : Allowed2gReadResult

    /** The read failed, for example no active subscription in the slot. */
    data class Failed(val reason: String) : Allowed2gReadResult
}

/** A failure of a telephony call that the port maps to a result. */
class TelephonyCallException(val unsupported: Boolean, reason: String) : RuntimeException(reason)

/**
 * The privileged telephony calls of the phone process. Each call throws [TelephonyCallException]
 * on failure: unsupported when the framework says the modem does not support it.
 */
interface PrivilegedTelephony {
    /** The allowed network types bitmask of [slot] for [reason]. */
    fun allowedNetworkTypes(slot: Int, reason: Int): Long

    /** Sets the allowed network types bitmask of [slot] for [reason]. */
    fun setAllowedNetworkTypes(slot: Int, reason: Int, bitmask: Long)

    /** The active subscription ID of [slot] now. Throws when the slot has none. */
    fun subscriptionOf(slot: Int): Int = throw TelephonyCallException(unsupported = true, "no_method")

    /**
     * The mask for [reason] that the phone object of [slot] holds, read from the phone object, or
     * null when the phone object cannot be read on this build.
     */
    fun phoneObjectMask(slot: Int, reason: Int): Long? = null

    /**
     * True when the phone object of [slot] has loaded the allowed network types of its SIM from
     * the subscription database; null when this build does not show it.
     */
    fun allowedTypesLoaded(slot: Int): Boolean? = null

    /** The null cipher and integrity preference: true allows null ciphering. */
    fun nullCipherAllowed(): Boolean

    fun setNullCipherAllowed(allowed: Boolean)

    /** The cellular identifier disclosure notifications switch. */
    fun identifierDisclosureNotifications(): Boolean

    fun setIdentifierDisclosureNotifications(on: Boolean)

    /** The null cipher (security algorithm update) notifications switch. */
    fun nullCipherNotifications(): Boolean

    fun setNullCipherNotifications(on: Boolean)
}

/**
 * The privileged radio policy calls that the app asks the hook to make inside the phone process.
 *
 * - Each change reads the value first, applies it, reads it back and returns the prior and new
 *   values. A read-back that does not match is a failure, with the prior value for the revert.
 * - An API that the framework reports as unsupported returns [PrivilegedResult.Unsupported]. No
 *   call throws into telephony.
 * - N1 mode has no app-reachable API. The phone process sets it from carrier config and IMS, and
 *   NightJar never calls it: it is always unsupported here.
 */
class PrivilegedCalls internal constructor(
    private val telephony: () -> PrivilegedTelephony?,
) {
    /**
     * Allows or disallows 2G on [slot] through the "enable 2G" reason of the allowed network types.
     *
     * A read-back that still gives the prior mask is [NOT_TAKEN]: the phone process kept its mask.
     * Android drops this write while it has not loaded the allowed network types of the SIM from its
     * subscription database, for example in the first seconds after a modem restart. A read-back
     * with any other mask is a read-back mismatch.
     */
    fun setAllowed2G(slot: Int, allowed: Boolean): PrivilegedResult =
        guarded {
            if (slot !in 0..MAX_SLOT) return@guarded PrivilegedResult.Refused("bad_slot")
            val port = it
            val prior = port.allowedNetworkTypes(slot, REASON_ENABLE_2G)
            val wanted = if (allowed) prior or BITMASK_2G else prior and BITMASK_2G.inv()
            if (wanted == prior) return@guarded PrivilegedResult.Applied(prior.toString(), prior.toString())
            port.setAllowedNetworkTypes(slot, REASON_ENABLE_2G, wanted)
            when (val now = port.allowedNetworkTypes(slot, REASON_ENABLE_2G)) {
                wanted -> PrivilegedResult.Applied(prior.toString(), now.toString())
                prior -> PrivilegedResult.Failed(NOT_TAKEN, prior.toString())
                else -> PrivilegedResult.Failed("read_back_mismatch", prior.toString())
            }
        }

    /**
     * Reads the "enable 2G" mask of [slot] in the phone process, with the active subscription ID of
     * the slot and the loaded state of the phone object. The phone object of the slot (the phone ID
     * is the slot index) is read first, so no subscription ID mapping can pick another SIM.
     */
    fun readAllowed2G(slot: Int): Allowed2gReadResult {
        if (slot !in 0..MAX_SLOT) return Allowed2gReadResult.Failed("bad_slot")
        val port = try {
            telephony()
        } catch (_: Throwable) {
            null
        } ?: return Allowed2gReadResult.Failed("no_phone_process")
        return try {
            val subId = port.subscriptionOf(slot)
            val mask = port.phoneObjectMask(slot, REASON_ENABLE_2G) ?: port.allowedNetworkTypes(slot, REASON_ENABLE_2G)
            Allowed2gReadResult.Read(Allowed2gRead(subId, mask, port.allowedTypesLoaded(slot)))
        } catch (e: TelephonyCallException) {
            if (e.unsupported) Allowed2gReadResult.Unsupported(e.message ?: "unsupported") else Allowed2gReadResult.Failed(e.message ?: "failed")
        } catch (e: Exception) {
            Allowed2gReadResult.Failed(e.javaClass.simpleName.ifEmpty { "failed" })
        }
    }

    /** Requires ciphering: [required] true turns off the null cipher and integrity preference. */
    fun requireCipher(required: Boolean): PrivilegedResult =
        toggle(
            read = { !it.nullCipherAllowed() },
            write = { port, on -> port.setNullCipherAllowed(!on) },
            wanted = required,
        )

    /** Turns the cellular identifier disclosure notifications on or off. */
    fun setIdentifierTransparency(on: Boolean): PrivilegedResult =
        toggle(
            read = { it.identifierDisclosureNotifications() },
            write = { port, v -> port.setIdentifierDisclosureNotifications(v) },
            wanted = on,
        )

    /** Turns the security algorithm update (null cipher) notifications on or off. */
    fun setSecurityAlgorithmsUpdated(on: Boolean): PrivilegedResult =
        toggle(
            read = { it.nullCipherNotifications() },
            write = { port, v -> port.setNullCipherNotifications(v) },
            wanted = on,
        )

    /** N1 mode: never called by NightJar. */
    fun setN1Mode(@Suppress("UNUSED_PARAMETER") enabled: Boolean): PrivilegedResult =
        guarded {
            PrivilegedResult.Unsupported("no_app_api")
        }

    private fun toggle(
        read: (PrivilegedTelephony) -> Boolean,
        write: (PrivilegedTelephony, Boolean) -> Unit,
        wanted: Boolean,
    ): PrivilegedResult = guarded { port ->
        val prior = read(port)
        if (prior == wanted) return@guarded PrivilegedResult.Applied(prior.toString(), prior.toString())
        write(port, wanted)
        val now = read(port)
        if (now == wanted) {
            PrivilegedResult.Applied(prior.toString(), now.toString())
        } else {
            PrivilegedResult.Failed("read_back_mismatch", prior.toString())
        }
    }

    /** Runs [block] against the phone process. */
    private inline fun guarded(block: (PrivilegedTelephony) -> PrivilegedResult): PrivilegedResult {
        val port = try {
            telephony()
        } catch (_: Throwable) {
            null
        } ?: return PrivilegedResult.Unsupported("no_phone_process")
        // A throw before the write leaves the value as it was; a throw after it is a failure that
        // the caller checks with a fresh read before any revert.
        return try {
            block(port)
        } catch (e: TelephonyCallException) {
            if (e.unsupported) {
                PrivilegedResult.Unsupported("modem_unsupported")
            } else {
                PrivilegedResult.Failed(e.message ?: "failed", null)
            }
        } catch (e: Exception) {
            PrivilegedResult.Failed(e.javaClass.simpleName.ifEmpty { "failed" }, null)
        }
    }

    companion object {
        /** `TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_ENABLE_2G`. */
        const val REASON_ENABLE_2G: Int = 3

        /** `TelephonyManager.NETWORK_TYPE_BITMASK_2G`: GSM, GPRS, EDGE, CDMA and 1xRTT. */
        const val BITMASK_2G: Long = (1L shl 15) or (1L shl 0) or (1L shl 1) or (1L shl 3) or (1L shl 6)

        /** The failure reason of a 2G write that the phone process did not take: the mask stayed as it was. */
        const val NOT_TAKEN: String = "not_taken"

        private const val MAX_SLOT = 7

        /** The calls of this process. The app's command dispatcher calls it. */
        val process: PrivilegedCalls by lazy {
            PrivilegedCalls { AndroidPrivilegedTelephony.inThisProcess() }
        }
    }
}
