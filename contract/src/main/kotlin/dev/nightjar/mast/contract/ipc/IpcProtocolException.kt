package dev.nightjar.mast.contract.ipc

import java.io.IOException

/**
 * The peer broke the frame format. The receiver must close the connection.
 *
 * @property reason What is wrong with the input.
 * @since apiLevel 1
 */
public class IpcProtocolException(
    public val reason: Reason,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause) {

    /** Kind of frame format error. */
    public enum class Reason {
        /** The length prefix is larger than IpcConstants.MAX_FRAME_BYTES. */
        FRAME_TOO_LARGE,

        /** The stream ended inside a length prefix or inside a frame body. */
        TRUNCATED,

        /** The frame body is not a valid encoded Frame. */
        MALFORMED,
    }
}
