package dev.nightjar.mast.quality.tests.writegate

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.os.SystemClock
import dev.nightjar.mast.contract.ipc.FrameCodec
import dev.nightjar.mast.contract.ipc.IpcConstants
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.Configure
import nightjar.contract.v1.EfsPathPayload
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.Frame
import nightjar.contract.v1.Hello
import nightjar.contract.v1.JournalMirror
import nightjar.contract.v1.QmiRequestPayload
import nightjar.contract.v1.RestoreAll
import nightjar.contract.v1.RestoreReport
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
 * What a read of a modem target gave: the command status, the error code and the SHA-256 of the
 * result payload. Only the digest is kept, so an identity value (for example an IMEI file) is
 * never held or logged.
 */
internal data class ReadSnapshot(val status: CommandResult.Status, val errorCode: String, val payloadSha256: String)

/**
 * A minimal bridge client for the lab-device write-gate tests. It speaks the app protocol on the
 * bridge socket: Hello, Configure, Command, WriteRequest and RestoreAll. It sends no
 * Heartbeat (the protocol has no periodic check-in) and skips frames that a test does not wait for
 * (events, health, heartbeats from an older bridge).
 *
 * Every wait has a timeout. A closed connection, a HelloReject or a Configure refusal fails the
 * test with the reason. The client never logs payload bytes.
 */
internal class BridgeTestClient private constructor(private val socket: LocalSocket) : Closeable {

    private val output = socket.outputStream
    private val frames = LinkedBlockingQueue<Result<Frame>>()
    private val nextCommandId = AtomicLong(1)

    @Volatile
    private var closed = false

    private val reader = Thread({ readLoop() }, "bridge-test-reader").apply {
        isDaemon = true
    }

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

    // Waits for the first frame that [pick] maps to a value. Other frames are skipped. A
    // HelloReject, a Goodbye or a closed connection fails at once.
    private fun <T : Any> await(what: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS, pick: (Frame) -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val left = deadline - SystemClock.elapsedRealtime()
            check(left > 0) { "No $what from the bridge within $timeoutMs ms." }
            val next = frames.poll(left, TimeUnit.MILLISECONDS) ?: continue
            val frame = next.getOrElse { throw IllegalStateException("Waiting for $what: ${it.message}", it) }
            frame.hello_reject?.let { error("The bridge refused the connection: ${it.reason}.") }
            frame.goodbye?.let { error("The bridge said goodbye while waiting for $what: ${it.reason}.") }
            pick(frame)?.let { return it }
        }
    }

    // Returns the first frame that [pick] maps to a value within [timeoutMs], or null.
    private fun <T : Any> poll(timeoutMs: Long, pick: (Frame) -> T?): T? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0) return null
            val frame = frames.poll(left, TimeUnit.MILLISECONDS)?.getOrNull() ?: return null
            pick(frame)?.let { return it }
        }
    }

    private fun handshake(setup: LabSetup) {
        val random = SecureRandom()
        send(
            Frame(
                hello = Hello(
                    api_level = IpcConstants.IPC_API_LEVEL,
                    schema_minor = setup.schemaMinor,
                    app_version = "quality-tests",
                    identifier_salt = ByteArray(IpcConstants.IDENTIFIER_SALT_BYTES).also(random::nextBytes)
                        .toByteString(),
                    session_nonce = ByteArray(NONCE_BYTES).also(random::nextBytes).toByteString(),
                ),
            ),
        )
        await("HelloAck") { it.hello_ack }
        send(
            Frame(
                configure = Configure(
                    profile_bytes = setup.profileBytes.toByteString(),
                    profile_sig = setup.profileSig.toByteString(),
                    qdb_sha256 = setup.qdbSha256.toByteString(),
                    app_uid = Process.myUid(),
                    cert_pin = setup.certPin.toByteString(),
                ),
            ),
        )
        // The bridge answers a refused Configure with a CommandResult that has id 0.
        val refusal = poll(CONFIGURE_SETTLE_MS) { frame -> frame.command_result?.takeIf { it.id == 0L } }
        check(refusal == null) { "The bridge refused the lab profile: ${refusal?.status} ${refusal?.error_code}." }
    }

    /** Runs one command and returns its result. */
    fun command(kind: Command.Kind, payload: ByteString = ByteString.EMPTY, readOnly: Boolean): CommandResult {
        val id = nextCommandId.getAndIncrement()
        send(
            Frame(
                command = Command(
                    id = id,
                    kind = kind,
                    payload = payload,
                    timeout_ms = COMMAND_TIMEOUT_MS.toInt(),
                    read_only = readOnly,
                ),
            ),
        )
        return await("CommandResult $id", COMMAND_TIMEOUT_MS + DEFAULT_TIMEOUT_MS) { frame ->
            frame.command_result?.takeIf { it.id == id }
        }
    }

    /**
     * Mirrors the journal to the bridge with one open entry for each of [txnIds], so that the
     * bridge knows these transactions. An empty list closes every entry. Fails unless the bridge
     * answers STATUS_OK.
     */
    fun syncJournal(txnIds: List<Long>, target: String) {
        val mirror = JournalMirror(
            entries = txnIds.map { txn ->
                JournalMirror.Entry(
                    txn_id = txn,
                    action_id = TEST_ACTION_ID,
                    target = target,
                    prev_absent = false,
                    state = EnforcementEvent.Phase.PHASE_BEGIN,
                )
            },
        )
        val result = command(Command.Kind.KIND_JOURNAL_SYNC, mirror.encodeByteString(), readOnly = false)
        check(result.status == CommandResult.Status.STATUS_OK) {
            "The journal sync failed: ${result.status} ${result.error_code}."
        }
    }

    /** Reads a modem file and returns a digest snapshot of the answer. */
    fun readEfs(path: String): ReadSnapshot =
        snapshot(command(Command.Kind.KIND_EFS_READ, EfsPathPayload(path = path).encodeByteString(), readOnly = true))

    /** Sends one read-only modem request and returns a digest snapshot of the answer. */
    fun readQmi(service: Int, msgId: Int): ReadSnapshot {
        val payload = QmiRequestPayload(service = service, msg_id = msgId).encodeByteString()
        return snapshot(command(Command.Kind.KIND_QMI_REQUEST, payload, readOnly = true))
    }

    /** Sends one write request and returns the bridge answer with the same txn_id. */
    fun write(request: WriteRequest): WriteResult {
        send(Frame(write_request = request))
        return await("WriteResult for txn ${request.txn_id}") { frame ->
            frame.write_result?.takeIf { it.txn_id == request.txn_id }
        }
    }

    /** Sends RestoreAll and returns the report with the same request_id. */
    fun restoreAll(requestId: Long): RestoreReport {
        send(Frame(restore_all = RestoreAll(request_id = requestId)))
        return await("RestoreReport $requestId", RESTORE_TIMEOUT_MS) { frame ->
            frame.restore_report?.takeIf { it.request_id == requestId }
        }
    }

    override fun close() {
        closed = true
        runCatching { socket.shutdownInput() }
        runCatching { socket.shutdownOutput() }
        runCatching { socket.close() }
        reader.join(DEFAULT_TIMEOUT_MS)
    }

    companion object {
        /** The bridge socket in the abstract Unix socket namespace. */
        const val SOCKET_NAME: String = "nightjar_mast_bridge"

        /** The action ID of the journal entries that the tests open. */
        const val TEST_ACTION_ID: String = "quality_write_gate_test"

        const val DEFAULT_TIMEOUT_MS: Long = 5_000L
        private const val COMMAND_TIMEOUT_MS: Long = 5_000L
        private const val RESTORE_TIMEOUT_MS: Long = 30_000L
        private const val CONFIGURE_SETTLE_MS: Long = 1_000L
        private const val NONCE_BYTES = 16

        /** Connects to the bridge and runs Hello and Configure with the lab profile. */
        fun connect(setup: LabSetup): BridgeTestClient {
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
            } catch (e: IOException) {
                runCatching { socket.close() }
                throw IllegalStateException("The bridge socket is not reachable. Start the bridge for the lab.", e)
            }
            val client = BridgeTestClient(socket)
            try {
                client.reader.start()
                client.handshake(setup)
            } catch (e: Throwable) {
                client.close()
                throw e
            }
            return client
        }

        private fun snapshot(result: CommandResult): ReadSnapshot {
            val digest = MessageDigest.getInstance("SHA-256").digest(result.payload.toByteArray())
            return ReadSnapshot(result.status, result.error_code, digest.joinToString("") { "%02x".format(it) })
        }
    }
}
