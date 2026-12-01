package dev.nightjar.mast.downloader.http

import android.net.TrafficStats
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/** Tags one socket so that traffic accounting can tell downloader sockets from all others. */
public fun interface SocketTagger {
    public fun tag(socket: Socket)
}

/** Tags sockets with the downloader [TrafficStats] tag. */
public object TrafficStatsSocketTagger : SocketTagger {
    /** The tag every downloader socket carries. */
    public const val DOWNLOADER_TAG: Int = 0x4E4A0001

    // Not verified on a device: that traffic stats report tag 0x4E4A0001 for these sockets.
    override fun tag(socket: Socket) {
        // The thread tag is set first: the file descriptor is made by the next line, and the system
        // tags (and checks) a socket when its descriptor is made. Made untagged, the network guard
        // stops the app. Reading an option forces the descriptor to exist, because tagSocket needs one.
        val previous = TrafficStats.getThreadStatsTag()
        TrafficStats.setThreadStatsTag(DOWNLOADER_TAG)
        try {
            socket.reuseAddress
            TrafficStats.tagSocket(socket)
        } finally {
            TrafficStats.setThreadStatsTag(previous)
        }
    }
}

/**
 * Wraps a [SocketFactory] so that every socket it makes is tagged before it connects.
 * No socket leaves this factory untagged.
 */
public class TaggingSocketFactory(private val delegate: SocketFactory, private val tagger: SocketTagger) :
    SocketFactory() {

    override fun createSocket(): Socket = tagged(delegate.createSocket())

    // The connecting forms make an unconnected socket, tag it, then connect it, so no byte leaves untagged.
    override fun createSocket(host: String, port: Int): Socket = connected(InetSocketAddress(host, port), null)

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connected(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket = connected(InetSocketAddress(host, port), null)

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        connected(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))

    private fun connected(remote: InetSocketAddress, local: InetSocketAddress?): Socket {
        val socket = tagged(delegate.createSocket())
        try {
            if (local != null) socket.bind(local)
            socket.connect(remote)
        } catch (error: IOException) {
            socket.close()
            throw error
        }
        return socket
    }

    private fun tagged(socket: Socket): Socket {
        tagger.tag(socket)
        return socket
    }
}
