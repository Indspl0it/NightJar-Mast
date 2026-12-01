package dev.nightjar.mast.quality.tests.security

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.quality.levels.DeviceSmoke
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A process that is not the app connects to the bridge socket. The test APK has its own UID, and
 * the host script can also re-sign it with a throw-away key, so this covers a caller with a
 * different UID and a different signing key. The bridge must close the connection before it
 * sends any frame, and log one more authentication reject.
 *
 * Read-only: the test only connects and reads. It never writes to the socket.
 */
@DeviceSmoke
@RunWith(AndroidJUnit4::class)
class BridgeSocketAuthTest {

    @Test
    fun aCallerThatIsNotTheAppIsClosedBeforeAnyFrame() {
        assertNotEquals("the test must not run as root or system", 0, Process.myUid())
        val mark = DeviceShell.epochMark() ?: throw AssertionError("the device clock is not readable")
        // logcat -T has one-second steps. Start after the mark so an older reject cannot count.
        Thread.sleep(MARK_GAP_MS)

        val outcome = connectAndRead()

        Thread.sleep(LOG_SETTLE_MS)
        val rejects = DeviceShell.bridgeRejectsSince(mark)
        when (outcome) {
            is Outcome.NotRunning -> fail("the bridge socket is not there (${outcome.error}). Start the app first.")
            is Outcome.KeptOpen -> fail("the bridge kept the connection open for $READ_TIMEOUT_MS ms")
            is Outcome.Closed -> {
                assertEquals("bytes the bridge sent before it closed the connection", 0, outcome.bytesBeforeClose)
                assertTrue("the bridge log shows no new AUTH_REJECT line (found $rejects)", rejects >= 1)
            }
        }
    }

    private sealed interface Outcome {
        data class NotRunning(val error: String) : Outcome
        data object KeptOpen : Outcome
        data class Closed(val bytesBeforeClose: Int) : Outcome
    }

    private fun connectAndRead(): Outcome {
        val socket = LocalSocket()
        return try {
            try {
                socket.connect(LocalSocketAddress(BRIDGE_SOCKET, LocalSocketAddress.Namespace.ABSTRACT))
            } catch (error: IOException) {
                return Outcome.NotRunning(error.message ?: error.javaClass.simpleName)
            }
            socket.soTimeout = READ_TIMEOUT_MS
            readUntilClosed(socket)
        } finally {
            try {
                socket.close()
            } catch (_: IOException) {
                // Already closed by the bridge.
            }
        }
    }

    private fun readUntilClosed(socket: LocalSocket): Outcome {
        val buffer = ByteArray(BUFFER_BYTES)
        var bytes = 0
        val deadline = System.nanoTime() + READ_TIMEOUT_MS * NANOS_PER_MS
        while (System.nanoTime() < deadline) {
            val read = try {
                socket.inputStream.read(buffer)
            } catch (_: SocketTimeoutException) {
                return Outcome.KeptOpen
            } catch (_: IOException) {
                // A reset is the bridge closing the connection.
                return Outcome.Closed(bytes)
            }
            if (read < 0) return Outcome.Closed(bytes)
            // Count only: the content is never logged.
            bytes = (bytes + read).coerceAtMost(Int.MAX_VALUE - BUFFER_BYTES)
        }
        return Outcome.KeptOpen
    }

    private companion object {
        const val BRIDGE_SOCKET = "nightjar_mast_bridge"
        const val READ_TIMEOUT_MS = 3_000
        const val NANOS_PER_MS = 1_000_000L
        const val BUFFER_BYTES = 4_096
        const val MARK_GAP_MS = 1_100L
        const val LOG_SETTLE_MS = 1_000L
    }
}
