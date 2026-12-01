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
     */
    fun setAllowed2G(slot: Int, allowed: Boolean): PrivilegedResult =
        guarded {
            if (slot !in 0..MAX_SLOT) return@guarded PrivilegedResult.Refused("bad_slot")
            val port = it
            val prior = port.allowedNetworkTypes(slot, REASON_ENABLE_2G)
            val wanted = if (allowed) prior or BITMASK_2G else prior and BITMASK_2G.inv()
            if (wanted == prior) return@guarded PrivilegedResult.Applied(prior.toString(), prior.toString())
            port.setAllowedNetworkTypes(slot, REASON_ENABLE_2G, wanted)
            val now = port.allowedNetworkTypes(slot, REASON_ENABLE_2G)
            if (now == wanted) {
                PrivilegedResult.Applied(prior.toString(), now.toString())
            } else {
                PrivilegedResult.Failed("read_back_mismatch", prior.toString())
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

        private const val MAX_SLOT = 7

        /** The calls of this process. The app's command dispatcher calls it. */
        val process: PrivilegedCalls by lazy {
            PrivilegedCalls { AndroidPrivilegedTelephony.inThisProcess() }
        }
    }
}
