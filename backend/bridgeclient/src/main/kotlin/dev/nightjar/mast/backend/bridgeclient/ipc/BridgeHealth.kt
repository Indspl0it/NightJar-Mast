package dev.nightjar.mast.backend.bridgeclient.ipc

import nightjar.contract.v1.DecoderStats
import nightjar.contract.v1.Health

/** Connection state of the bridge client. */
enum class BridgeState {
    /** The client did not try to connect yet. Nothing is known about the bridge. */
    UNKNOWN,

    /** The client is connecting or doing the set-up. */
    CONNECTING,

    /** Set-up is complete. Events arrive and commands can go to the bridge. */
    UP,

    /** No connection. The client waits for an event that can bring the bridge back. */
    DOWN,

    /**
     * The bridge refused this app or its values, for example an API level mismatch or a profile
     * that does not verify. The client waits for an event, with no timer, before it tries again.
     */
    REFUSED,

    /** The client was stopped. */
    STOPPED,
}

/**
 * Bridge status as the client sees it.
 *
 * Unknown values are null, never a default that looks healthy.
 *
 * @property state Connection state.
 * @property reason Machine-readable reason for [BridgeState.DOWN] and [BridgeState.REFUSED], one
 *   of [BridgeReasons] or a refusal code from the bridge. Null in the other states.
 * @property bridgeVersion Bridge version from the last accepted `HelloAck`.
 * @property sessionId Session identifier of the current connection. Null when not connected.
 * @property capabilities Bridge-level capability IDs from the current `HelloAck`.
 * @property status The last `Health` frame of the current connection. Null until the first one.
 */
data class BridgeHealth(
    val state: BridgeState,
    val reason: String? = null,
    val bridgeVersion: String? = null,
    val sessionId: Long? = null,
    val capabilities: List<String> = emptyList(),
    val status: Health? = null,
) {
    /** Decoder counters from the last `Health` frame. Null when unknown. */
    val decoderStats: DecoderStats? get() = status?.decoder

    /**
     * Requests that the modem of this phone refuses, from the last `Health` frame: each name
     * once, in the order of the frame, as a safe code (lower-case letters, digits and `_`). Empty
     * when the frame lists none or there is no frame. The screen shows each one with the text
     * "The modem refuses <request> on this phone."
     */
    val unsupportedRequests: List<String>
        get() = status?.unsupported_requests.orEmpty()
            .map { BridgeClient.sanitizeCode(it) }
            .distinct()
            .take(MAX_UNSUPPORTED_REQUESTS)

    companion object {
        /** The state before the first connection attempt. */
        val INITIAL: BridgeHealth = BridgeHealth(BridgeState.UNKNOWN)

        /** The most unsupported requests that [unsupportedRequests] lists. */
        const val MAX_UNSUPPORTED_REQUESTS: Int = 32
    }
}

/** Reasons that [BridgeHealth.reason] can hold, apart from refusal codes from the bridge. */
object BridgeReasons {
    /** The bridge API level range does not include the API level of the app. */
    const val API_MISMATCH: String = "bridge_api_mismatch"

    /** The bridge cannot use the event schema version of the app. */
    const val SCHEMA_MISMATCH: String = "bridge_schema_mismatch"

    /** The socket did not open, for example because the bridge does not run. */
    const val CONNECT_FAILED: String = "connect_failed"

    /**
     * The process on the bridge socket is not root, so it is not the bridge. Any app can take the
     * abstract socket name while the bridge does not run. The client closed the connection before
     * it sent a frame.
     */
    const val BRIDGE_NOT_VERIFIED: String = "bridge_not_verified"

    /** The bridge closed the connection. */
    const val SOCKET_CLOSED: String = "socket_closed"

    /**
     * No frame came from the bridge for longer than a limit. This client no longer sets it: the
     * protocol has no periodic check-in. It stays so that a stored or logged reason keeps its name.
     */
    const val PEER_DOWN: String = "peer_down"

    /** The bridge did not answer `Hello` in time. */
    const val HANDSHAKE_TIMEOUT: String = "handshake_timeout"

    /** A write to the bridge did not complete in time. */
    const val WRITE_TIMEOUT: String = "write_timeout"

    /** A frame from the bridge was too large. */
    const val FRAME_TOO_LARGE: String = "frame_too_large"

    /** A frame from the bridge was not valid, or the stream ended inside a frame. */
    const val MALFORMED_FRAME: String = "malformed_frame"

    /** The bridge sent a frame that the protocol does not permit at that time. */
    const val PROTOCOL_ERROR: String = "protocol_error"

    /** Another app connection is active on the bridge. */
    const val BUSY: String = "bridge_busy"

    /** The bridge refused `Hello` for a reason that is not an API or schema mismatch. */
    const val HELLO_REJECTED: String = "hello_rejected"

    /** The bridge ended the session with `Goodbye`. The bridge reason follows this prefix. */
    const val GOODBYE_PREFIX: String = "goodbye_"

    /** The session values are not ready, for example before the profile is loaded. */
    const val CONFIG_UNAVAILABLE: String = "config_unavailable"

    /** The client was stopped. */
    const val STOPPED: String = "client_stopped"

    /** An unexpected failure in the client ended the attempt. */
    const val CLIENT_ERROR: String = "client_error"
}
