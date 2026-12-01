package dev.nightjar.mast.dal.registry.probe.checks

import kotlinx.coroutines.flow.Flow

/**
 * The read-only answers that the capability probe needs and that no device layer provider
 * interface supplies. The app wires one implementation over the bridge client, the boot module
 * and the hook. The probe never imports a backend module.
 *
 * Every method only reads. No method changes modem state, a setting or a file. A method returns
 * null when it cannot tell, and the probe then records the check as unknown, never as supported.
 * A method may also throw; the probe records that as unknown too. The probe bounds every call in
 * time, so a method that does not return is cancelled.
 */
interface ProbeSources {
    /** True when the root grant (`su`) is given to the app, false when it is refused. */
    suspend fun rootGranted(): Boolean?

    /** Reads one system property, for example `ro.board.platform`. Null when it is not set. */
    suspend fun systemProperty(name: String): String?

    /** The QRTR service numbers that the service lookup lists now. */
    suspend fun qrtrServices(): Set<Long>?

    /**
     * The modem log frames that arrive while the probe listens. The flow is cold: it starts on
     * collection and stops when the collector stops. The probe applies and restores the log masks
     * itself through the modem command channel.
     */
    fun otaLogFrames(): Flow<OtaLogFrame>

    /** The version of the Android radio interface and the result of each security API call. */
    suspend fun radioInterface(): RadioInterfaceInfo?

    /** True when the device-family hook is loaded in the phone process. */
    suspend fun oemHookLoaded(): Boolean?

    /** True when the hook resolved the handler for the modem key log. */
    suspend fun oemKeyLogHandlerResolved(): Boolean?

    /**
     * True when the guarded writer of the bridge answers. The probe never sends a write to check
     * this.
     */
    suspend fun guardedWriterReachable(): Boolean?

    /** True when the boot module service is present. */
    suspend fun moduleServicePresent(): Boolean?

    /** The last heartbeat of the hook, or null when it cannot tell. */
    suspend fun hookHeartbeat(): HookHeartbeat?
}

/**
 * One modem log frame as the probe sees it.
 *
 * @property logCode The log code, 0 to 0xFFFF. For a [wrapped] frame it is the code of the
 *   payload inside the container.
 * @property wrapped True when the frame arrived inside an encrypted `0x9E` container.
 */
data class OtaLogFrame(val logCode: Int, val wrapped: Boolean)

/**
 * What the Android radio interface reports.
 *
 * @property version The interface version text, or null when it cannot be read.
 * @property apis The result of each security API call, keyed by the API name.
 */
data class RadioInterfaceInfo(val version: String?, val apis: Map<String, ApiResult>)

/** The result of one radio interface API call. */
enum class ApiResult(val key: String) {
    /** The call works. */
    WORKS("works"),

    /** The interface does not have the call. */
    NOT_SUPPORTED("not_supported"),

    /** The call exists but failed. */
    FAILED("failed"),

    /** The result is not known. */
    UNKNOWN("unknown"),
    ;

    companion object {
        /** The value for [key], or null for an unknown key. */
        fun fromKey(key: String): ApiResult? = entries.firstOrNull { it.key == key }
    }
}

/** The last heartbeat of the hook. */
sealed interface HookHeartbeat {
    /**
     * A heartbeat arrived.
     *
     * @property ageMs The time since the last heartbeat, in milliseconds.
     */
    data class Received(val ageMs: Long) : HookHeartbeat

    /** No heartbeat arrived since the app started. */
    data object Never : HookHeartbeat
}
