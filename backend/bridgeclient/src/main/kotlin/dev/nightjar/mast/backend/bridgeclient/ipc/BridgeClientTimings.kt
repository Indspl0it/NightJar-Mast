package dev.nightjar.mast.backend.bridgeclient.ipc

/**
 * Time limits of the bridge client, in milliseconds. The protocol has no periodic check-in, so
 * there is no heartbeat, peer-down or guard refresh time. Tests use shorter values.
 *
 * @property handshakeTimeoutMs Time for the bridge to answer `Hello`.
 * @property writeTimeoutMs Time for one frame write. A longer write ends the connection.
 * @property replyGraceMs Time added to a command time limit before the client stops waiting for
 *   the answer.
 * @property defaultCommandTimeoutMs Time limit of a command when the caller gives none.
 */
data class BridgeClientTimings(
    val handshakeTimeoutMs: Long = 5_000L,
    val writeTimeoutMs: Long = 5_000L,
    val replyGraceMs: Long = 2_000L,
    val defaultCommandTimeoutMs: Long = 5_000L,
) {
    init {
        require(handshakeTimeoutMs > 0 && writeTimeoutMs > 0 && replyGraceMs >= 0) {
            "Time limits must be positive"
        }
        require(defaultCommandTimeoutMs > 0) { "The command time limit must be positive" }
    }
}
