package dev.nightjar.mast.downloader.guard

import android.os.StrictMode
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.downloader.http.TrafficStatsSocketTagger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executor

/**
 * Runs the real StrictMode untagged-socket check on a device or emulator. The sockets connect to a
 * server on the loopback address only, so no data leaves the device.
 *
 * The guard runs in log-only mode here, so the test can count the violation. In the app the
 * default mode ends the process, which fails the instrumented run of any test that opens such a
 * socket.
 */
@RunWith(AndroidJUnit4::class)
class NetworkGuardInstrumentedTest {

    private lateinit var previousPolicy: StrictMode.VmPolicy
    private lateinit var server: ServerSocket
    private lateinit var acceptor: Thread

    @Before
    fun setUp() {
        previousPolicy = StrictMode.getVmPolicy()
        NetworkGuard.resetForTest()
        val installed = NetworkGuard.install(
            debuggable = true,
            failOnUntagged = false,
            currentPolicy = StrictMode::getVmPolicy,
            applyPolicy = StrictMode::setVmPolicy,
            executor = Executor { it.run() },
        )
        assertTrue("The guard must install in a test build.", installed)
        server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        acceptor = Thread {
            try {
                while (!server.isClosed) {
                    server.accept().use { client -> client.getInputStream().read(ByteArray(16)) }
                }
            } catch (e: java.io.IOException) {
                // The server closed at the end of the test.
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    @After
    fun tearDown() {
        server.close()
        acceptor.join(JOIN_MS)
        StrictMode.setVmPolicy(previousPolicy)
        NetworkGuard.resetForTest()
    }

    @Test
    fun anUntaggedSocketIsReported() {
        val before = NetworkGuard.violations

        Socket().use { socket -> sendOneByte(socket) }

        assertTrue(
            "An untagged socket that sends data must be reported.",
            waitFor(TIMEOUT_MS) { NetworkGuard.violations > before },
        )
    }

    @Test
    fun aSocketWithTheDownloaderTagIsNotReported() {
        val before = NetworkGuard.violations

        Socket().use { socket ->
            TrafficStatsSocketTagger.tag(socket)
            sendOneByte(socket)
        }

        // Give a late report the time to arrive, then check that none did.
        waitFor(QUIET_MS) { NetworkGuard.violations > before }
        assertEquals(before, NetworkGuard.violations)
    }

    private fun sendOneByte(socket: Socket) {
        socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort), TIMEOUT_MS.toInt())
        socket.getOutputStream().apply {
            write(1)
            flush()
        }
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (condition()) return true
            SystemClock.sleep(POLL_MS)
        }
        return condition()
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val QUIET_MS = 1_000L
        const val POLL_MS = 50L
        const val JOIN_MS = 2_000L
    }
}
