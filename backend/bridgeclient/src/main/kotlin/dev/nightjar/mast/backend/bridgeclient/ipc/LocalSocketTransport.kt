package dev.nightjar.mast.backend.bridgeclient.ipc

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Name of the bridge socket in the abstract Unix namespace. The bridge listens on this name. */
const val BRIDGE_SOCKET_NAME: String = "nightjar_mast_bridge"

/** The UID of the bridge process: it runs as root. */
const val BRIDGE_PEER_UID: Int = 0

/**
 * The process on the bridge socket is not the bridge: its UID is not [BRIDGE_PEER_UID].
 *
 * Names in the abstract namespace have no owner, so any app can bind the bridge name while the
 * bridge does not run.
 */
class UntrustedBridgeException(val peerUid: Int) :
    IOException("the process on the bridge socket is not root")

/**
 * Throws [UntrustedBridgeException] unless [peerUid] is the UID of the bridge.
 *
 * Only root processes have UID 0, and no app can get it, so this check alone keeps an app that
 * took the socket name from getting the frames of the app. The SELinux label of the peer is not
 * checked: the Java API has no call for it, and the UID check already excludes every app.
 */
@Throws(UntrustedBridgeException::class)
fun requireBridgePeer(peerUid: Int) {
    if (peerUid != BRIDGE_PEER_UID) throw UntrustedBridgeException(peerUid)
}

/**
 * Connects to the bridge through a Unix socket in the abstract namespace (AF_UNIX).
 *
 * This is the only production transport. It never opens a network socket. The bridge checks the
 * peer UID and the app signing certificate before it reads a frame. In the other direction, the
 * transport checks with the peer credentials of the socket (`SO_PEERCRED`) that the process on
 * the socket is root ([requireBridgePeer]) before the client sends any frame.
 */
class LocalSocketTransport(
    private val socketName: String = BRIDGE_SOCKET_NAME,
    private val peerUid: (LocalSocket) -> Int = { it.peerCredentials.uid },
) : BridgeTransport {

    @Throws(IOException::class)
    override fun open(): BridgeConnection {
        val socket = LocalSocket()
        try {
            socket.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            requireBridgePeer(peerUid(socket))
            return LocalSocketConnection(socket, socket.inputStream, socket.outputStream)
        } catch (e: IOException) {
            closeQuietly(socket)
            throw e
        }
    }

    private class LocalSocketConnection(
        private val socket: LocalSocket,
        override val input: InputStream,
        override val output: OutputStream,
    ) : BridgeConnection {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            // Shut down both directions first: that wakes a thread that waits in read or write.
            try {
                socket.shutdownInput()
            } catch (_: IOException) {
                // The direction is already closed.
            }
            try {
                socket.shutdownOutput()
            } catch (_: IOException) {
                // The direction is already closed.
            }
            closeQuietly(socket)
        }
    }

    private companion object {
        fun closeQuietly(socket: LocalSocket) {
            try {
                socket.close()
            } catch (_: IOException) {
                // Nothing more to release.
            }
        }
    }
}
