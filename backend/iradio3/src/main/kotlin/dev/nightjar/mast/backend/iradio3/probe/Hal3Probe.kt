package dev.nightjar.mast.backend.iradio3.probe

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * The security APIs of the Android radio interface 3.0 that the probe records.
 *
 * @property methodName The method name on the telephony manager.
 * @property setter True for a method that changes a phone preference. A setter sends a request to
 *   the modem, so the probe never calls it.
 */
public enum class Hal3Api(public val methodName: String, public val setter: Boolean) {
    /** Reads whether the phone allows null ciphering and null integrity. */
    NULL_CIPHER_AND_INTEGRITY_GET("isNullCipherAndIntegrityPreferenceEnabled", setter = false),

    /** Allows or refuses null ciphering and null integrity. */
    NULL_CIPHER_AND_INTEGRITY_SET("setNullCipherAndIntegrityEnabled", setter = true),

    /** Reads whether the modem reports identifier disclosures. */
    IDENTIFIER_DISCLOSURE_GET("isCellularIdentifierDisclosureNotificationsEnabled", setter = false),

    /** Turns identifier disclosure reports on or off. */
    IDENTIFIER_DISCLOSURE_SET("setEnableCellularIdentifierDisclosureNotifications", setter = true),

    /** Reads whether the modem reports security algorithm updates (null cipher notifications). */
    NULL_CIPHER_NOTIFICATIONS_GET("isNullCipherNotificationsEnabled", setter = false),

    /** Turns security algorithm update reports on or off. */
    NULL_CIPHER_NOTIFICATIONS_SET("setNullCipherNotificationsEnabled", setter = true),

    /** Reads whether 5G standalone (N1) mode is on. */
    N1_MODE_GET("isN1ModeEnabled", setter = false),
}

/**
 * The getter that the framework checks with the same support test as [this] setter, or null for a
 * getter. The framework checks modem support before it writes the preference, so a getter that
 * throws for missing support proves that its setter throws the same.
 */
public fun Hal3Api.pairedGetter(): Hal3Api? = when (this) {
    Hal3Api.NULL_CIPHER_AND_INTEGRITY_SET -> Hal3Api.NULL_CIPHER_AND_INTEGRITY_GET
    Hal3Api.IDENTIFIER_DISCLOSURE_SET -> Hal3Api.IDENTIFIER_DISCLOSURE_GET
    Hal3Api.NULL_CIPHER_NOTIFICATIONS_SET -> Hal3Api.NULL_CIPHER_NOTIFICATIONS_GET
    Hal3Api.NULL_CIPHER_AND_INTEGRITY_GET,
    Hal3Api.IDENTIFIER_DISCLOSURE_GET,
    Hal3Api.NULL_CIPHER_NOTIFICATIONS_GET,
    Hal3Api.N1_MODE_GET,
    -> null
}

/** The recorded result of one API. */
public sealed interface ApiResult {
    /** The getter answered true. */
    public data object Works : ApiResult

    /** The getter answered false: the preference or the mode is off. */
    public data object ReturnsDisabled : ApiResult

    /**
     * The call threw. [exceptionClass] is the simple class name. The message is never kept,
     * because framework messages can hold device data.
     *
     * For a setter, the exception comes from its paired getter (see [pairedGetter]).
     */
    public data class Throws(val exceptionClass: String) : ApiResult

    /**
     * A setter that the probe did not call, because a call sends a request to the modem. Its
     * paired getter answered, so modem support is not excluded. The radio-policy action proves
     * the setter when it applies a change.
     */
    public data object NotCalled : ApiResult
}

/** The simple class names that the probe maps to a reason. */
public object Hal3Exceptions {
    /** The framework marked the feature unsupported, because the modem refused it at boot. */
    public const val UNSUPPORTED: String = "UnsupportedOperationException"

    /** The app does not hold the privileged phone-state permission. */
    public const val SECURITY: String = "SecurityException"

    /** The method does not exist on this Android version, or the hidden-API policy hides it. */
    public const val NO_SUCH_METHOD: String = "NoSuchMethodException"
}

/**
 * The result of one probe.
 *
 * @property networkHalVersion The version of the network radio interface as major to minor, or
 *   null when unknown. The framework reports interface version 3 as 2.2.
 * @property results One result for every [Hal3Api].
 */
public data class Hal3ProbeReport(
    val networkHalVersion: Pair<Int, Int>?,
    val results: Map<Hal3Api, ApiResult>,
) {
    init {
        require(results.keys == Hal3Api.entries.toSet()) { "A probe report needs a result for every API" }
    }

    /** The result of [api]. */
    public fun resultOf(api: Hal3Api): ApiResult = results.getValue(api)
}

/** Reads the radio interface 3.0 security APIs. The app implementation uses reflection. */
public interface Hal3ApiSurface {
    /** The network radio interface version as major to minor, or null when unknown. Never throws. */
    public fun networkHalVersion(): Pair<Int, Int>?

    /**
     * Calls the getter [api] and returns its answer. It throws what the framework throws. It is
     * never called for a setter. It can block, so call it on a background dispatcher.
     */
    public fun read(api: Hal3Api): Boolean
}

/**
 * Records the result of each security API, without a modem request.
 *
 * Only the getters are called. They read phone preferences and the support flags that the
 * framework set at boot. A setter gets the exception of its paired getter when that getter threw,
 * else [ApiResult.NotCalled].
 *
 * @property surface Reads the APIs.
 * @property dispatcher Runs the blocking framework calls.
 */
public class Hal3Probe(
    private val surface: Hal3ApiSurface,
    private val dispatcher: CoroutineDispatcher,
) {
    /** Calls every getter once and returns the report. Cancellation of the caller is passed on. */
    public suspend fun run(): Hal3ProbeReport = withContext(dispatcher) {
        val getters = Hal3Api.entries.filter { !it.setter }.associateWith { readOne(it) }
        val results = Hal3Api.entries.associateWith { api ->
            val getter = api.pairedGetter()
            when {
                getter == null -> getters.getValue(api)
                else -> getters.getValue(getter) as? ApiResult.Throws ?: ApiResult.NotCalled
            }
        }
        Hal3ProbeReport(networkHalVersion = halVersion(), results = results)
    }

    private fun readOne(api: Hal3Api): ApiResult = try {
        if (surface.read(api)) ApiResult.Works else ApiResult.ReturnsDisabled
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ApiResult.Throws(e.javaClass.simpleName.ifEmpty { GENERIC_EXCEPTION })
    }

    private fun halVersion(): Pair<Int, Int>? = try {
        surface.networkHalVersion()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private companion object {
        /** For an exception class without a simple name (an anonymous class). */
        const val GENERIC_EXCEPTION: String = "Exception"
    }
}
