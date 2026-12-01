package dev.nightjar.mast.backend.bridgeclient.ipc

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Opens byte-stream connections to the root bridge.
 *
 * The production transport is [LocalSocketTransport]: a Unix socket in the abstract namespace.
 * Tests use an in-process fake bridge. The client never opens a network socket.
 */
fun interface BridgeTransport {
    /**
     * Opens one connection.
     *
     * @throws IOException when the bridge does not accept the connection, for example because
     *   the bridge process is not running.
     */
    @Throws(IOException::class)
    fun open(): BridgeConnection
}

/**
 * One open connection to the bridge.
 *
 * One coroutine reads [input] and one coroutine writes [output]. [close] can come from any
 * thread, more than once, and must unblock a read or write that waits on the connection.
 */
interface BridgeConnection : Closeable {
    /** Bytes from the bridge. */
    val input: InputStream

    /** Bytes to the bridge. */
    val output: OutputStream

    /** Closes both directions. It never throws. */
    override fun close()
}
