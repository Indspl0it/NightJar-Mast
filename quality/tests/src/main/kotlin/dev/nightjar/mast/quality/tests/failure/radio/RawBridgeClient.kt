package dev.nightjar.mast.quality.tests.failure.radio

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.os.SystemClock
import dev.nightjar.mast.contract.ipc.FrameCodec
import dev.nightjar.mast.contract.ipc.IpcConstants
import dev.nightjar.mast.quality.tests.writegate.BridgeTestClient
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.Configure
import nightjar.contract.v1.EfsPathPayload
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.Frame
import nightjar.contract.v1.Hello
import nightjar.contract.v1.HelloAck
import nightjar.contract.v1.JournalMirror
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.Closeable
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * A bridge client that leaves the Configure step to the test. The write-gate client always
 * configures the signed lab profile; the profile failure test must send a profile that the bridge
 * refuses, and then see what the bridge does without a valid profile.
 *
 * Every wait has a timeout. The client never logs payload bytes, and it keeps only the SHA-256 of
 * a read answer. Tests run for less than the heartbeat limit, so it sends no heartbeat.
 */
internal class RawBridgeClient private constructor(private val socket: LocalSocket) : Closeable {

    private val output = socket.outputStream
    private val frames = LinkedBlockingQueue<Result<Frame>>()
    private val nextCommandId = AtomicLong(1)

    @Volatile
    private var closed = false

    private val reader = Thread({ readLoop() }, "raw-bridge-reader").apply { isDaemon = true }

    private fun readLoop() {
        try {
            val input = socket.inputStream
            while (!closed) {
                val frame = FrameCodec.readFrame(input) ?: break
                frames.put(Result.success(frame))
            }
            frames.put(Result.failure(IOException("The bridge closed the connection.")))
        } catch (e: IOException) {
            frames.put(Result.failure(e))
        }
    }

    private fun send(frame: Frame) {
        synchronized(output) { FrameCodec.writeFrame(output, frame) }
    }

    private fun <T : Any> poll(timeoutMs: Long, pick: (Frame) -> T?): T? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0) return null
            val next = frames.poll(left, TimeUnit.MILLISECONDS) ?: return null
            val frame = next.getOrElse { throw IllegalStateException("Bridge connection: ${it.message}", it) }
            frame.hello_reject?.let { error("The bridge refused the connection: ${it.reason}.") }
            frame.goodbye?.let { error("The bridge said goodbye: ${it.reason}.") }
            pick(frame)?.let { return it }
        }
    }

    private fun <T : Any> await(what: String, timeoutMs: Long = TIMEOUT_MS, pick: (Frame) -> T?): T =
        poll(timeoutMs, pick) ?: error("No $what from the bridge within $timeoutMs ms.")

    /** Sends Hello and returns the HelloAck. */
    fun hello(schemaMinor: Int): HelloAck {
        val random = SecureRandom()
        send(
            Frame(
                hello = Hello(
                    api_level = IpcConstants.IPC_API_LEVEL,
                    schema_minor = schemaMinor,
                    app_version = "quality-tests",
                    identifier_salt = ByteArray(IpcConstants.IDENTIFIER_SALT_BYTES).also(random::nextBytes)
                        .toByteString(),
                    session_nonce = ByteArray(NONCE_BYTES).also(random::nextBytes).toByteString(),
                ),
            ),
        )
        return await("HelloAck") { it.hello_ack }
    }

    /**
     * Sends Configure and returns the refusal (a CommandResult with id 0), or null when the bridge
     * sends none within the settle time.
     */
    fun configure(profile: ByteArray, signature: ByteArray, qdbSha256: ByteArray, certPin: ByteArray): CommandResult? {
        send(
            Frame(
                configure = Configure(
                    profile_bytes = profile.toByteString(),
                    profile_sig = signature.toByteString(),
                    qdb_sha256 = qdbSha256.toByteString(),
                    app_uid = Process.myUid(),
                    cert_pin = certPin.toByteString(),
                ),
            ),
        )
        return poll(CONFIGURE_SETTLE_MS) { frame -> frame.command_result?.takeIf { it.id == 0L } }
    }

    /** Mirrors one open journal entry for [txnId], or none for null. Returns the command status. */
    fun syncJournal(txnId: Long?, target: String): CommandResult.Status {
        val entries = listOfNotNull(txnId).map { txn ->
            JournalMirror.Entry(
                txn_id = txn,
                action_id = BridgeTestClient.TEST_ACTION_ID,
                target = target,
                prev_absent = false,
                state = EnforcementEvent.Phase.PHASE_BEGIN,
            )
        }
        val payload = JournalMirror(entries = entries).encodeByteString()
        return command(Command.Kind.KIND_JOURNAL_SYNC, payload, readOnly = false).status
    }

    /** Reads a modem file. Returns the status, the error code and the SHA-256 of the payload. */
    fun readEfs(path: String): String {
        val payload = EfsPathPayload(path = path).encodeByteString()
        val result = command(Command.Kind.KIND_EFS_READ, payload, readOnly = true)
        val digest = MessageDigest.getInstance("SHA-256").digest(result.payload.toByteArray())
        return "${result.status} ${result.error_code} ${digest.joinToString("") { "%02x".format(it) }}"
    }

    /** Sends one write request and returns the answer with the same txn_id. */
    fun write(request: WriteRequest): WriteResult {
        send(Frame(write_request = request))
        return await("WriteResult for txn ${request.txn_id}") { frame ->
            frame.write_result?.takeIf { it.txn_id == request.txn_id }
        }
    }

    private fun command(kind: Command.Kind, payload: ByteString, readOnly: Boolean): CommandResult {
        val id = nextCommandId.getAndIncrement()
        val command =
            Command(id = id, kind = kind, payload = payload, timeout_ms = TIMEOUT_MS.toInt(), read_only = readOnly)
        send(Frame(command = command))
        return await("CommandResult $id", TIMEOUT_MS * 2) { frame -> frame.command_result?.takeIf { it.id == id } }
    }

    override fun close() {
        closed = true
        runCatching { socket.shutdownInput() }
        runCatching { socket.shutdownOutput() }
        runCatching { socket.close() }
        reader.join(TIMEOUT_MS)
    }

    companion object {
        private const val TIMEOUT_MS = 5_000L
        private const val CONFIGURE_SETTLE_MS = 1_000L
        private const val NONCE_BYTES = 16

        fun connect(): RawBridgeClient {
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress(BridgeTestClient.SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
            } catch (e: IOException) {
                runCatching { socket.close() }
                throw IllegalStateException("The bridge socket is not reachable. Start the bridge for the lab.", e)
            }
            return RawBridgeClient(socket).also { it.reader.start() }
        }
    }
}
