package dev.nightjar.mast.backend.bridgeclient.ipc

import dev.nightjar.mast.contract.ipc.FrameCodec
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ExtAck
import nightjar.contract.v1.FileRead
import nightjar.contract.v1.FileReadResult
import nightjar.contract.v1.OfflineDecodeRequest
import nightjar.contract.v1.OfflineDecodeResult
import nightjar.contract.v1.RingDrain
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.EventBatch
import nightjar.contract.v1.Frame
import nightjar.contract.v1.HelloAck
import nightjar.contract.v1.ModemRestartRecord
import nightjar.contract.v1.HelloReject
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.RingEvents
import nightjar.contract.v1.RingReplay
import nightjar.contract.v1.SnapshotStatus
import nightjar.contract.v1.Source
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * In-process fake of the root bridge. It follows the merged bridge protocol: length-prefixed
 * frames, `HelloAck` with the ring range, `MonitoringGap` first when the ring lost the requested
 * event, id 0 answers for a refused `Configure`, and one connection at a time.
 *
 * Events carry their ring sequence number in `ts_elapsed_ns`, so a test can map a delivered
 * event back to its ring position.
 */
internal class FakeBridge(private val pipeCapacity: Int = 4 shl 20) : BridgeTransport {
    private val lock = Any()
    private val ring = ArrayList<Pair<Long, NormalizedEvent>>()
    private var nextSeq = 1L
    private val sessionIds = AtomicLong(0L)

    /** API level range in `HelloAck`. */
    @Volatile var minApi: Int = 1

    @Volatile var maxApi: Int = 1

    /** The API level range that the fake accepts in `Hello`. */
    @Volatile var acceptedApi: IntRange = 1..1

    /** When set, the fake answers `Hello` with this rejection. */
    @Volatile var helloReject: HelloReject.Reason? = null

    /** When true, the fake never answers `Hello`. */
    @Volatile var silentOnHello: Boolean = false

    /** When set, the fake answers `Configure` with this id 0 result. */
    @Volatile var configureRefusal: CommandResult? = null

    /** When true, `open` fails like a bridge that does not run. */
    @Volatile var refuseConnections: Boolean = false

    /** When true, the fake stops reading frames, so the client writer blocks on a full pipe. */
    @Volatile var readPaused: Boolean = false

    /** Events in one batch. */
    @Volatile var batchSize: Int = 4

    /** The modem restart record that `HelloAck` carries. Null sends none, like an older bridge. */
    @Volatile var modemRestarts: ModemRestartRecord? = null

    /** How the previous session ended, as `HelloAck` says it. */
    @Volatile var previousSessionEnd: HelloAck.SessionEnd = HelloAck.SessionEnd.SESSION_END_UNSPECIFIED

    /** When set, the fake sends this many complete batches, then half a frame, then closes. */
    @Volatile var killAfterBatches: Int? = null

    /** Answer for each command. Null sends no answer. */
    @Volatile var commandAnswer: (Command) -> CommandResult? = {
        CommandResult(id = it.id, status = CommandResult.Status.STATUS_OK)
    }

    /** Answer for each write. Null sends no answer. */
    @Volatile var writeAnswer: (WriteRequest) -> WriteResult? = {
        WriteResult(txn_id = it.txn_id, status = WriteResult.Status.STATUS_REFUSED_ALLOWLIST)
    }

    /** Parts that the fake sends for each ring drain. Empty sends none. */
    @Volatile var ringDrainAnswer: (RingDrain) -> List<RingEvents> = {
        listOf(RingEvents(request_id = it.request_id, version = 1, status = ExtStatus.EXT_STATUS_OK, last = true))
    }

    /** Answer for each file read. Null sends no answer. */
    @Volatile var fileReadAnswer: (FileRead) -> FileReadResult? = {
        FileReadResult(request_id = it.request_id, version = 1, status = ExtStatus.EXT_STATUS_OK, eof = true)
    }

    /** Parts that the fake sends when the last chunk of an imported file arrived. */
    @Volatile var offlineDecodeAnswer: (List<OfflineDecodeRequest>) -> List<OfflineDecodeResult> = {
        listOf(
            OfflineDecodeResult(
                request_id = it.first().request_id,
                version = 1,
                status = ExtStatus.EXT_STATUS_OK,
                last = true,
            ),
        )
    }

    private val offlineChunks = CopyOnWriteArrayList<OfflineDecodeRequest>()

    /** When set, the fake answers every ring replay with one part of this error status. */
    @Volatile var ringReplayRefusal: ExtStatus? = null

    /** Every frame from the client, over all connections, in arrival order. */
    val received = CopyOnWriteArrayList<Frame>()

    /** Monotonic time of each connection attempt. */
    val connectAttempts = CopyOnWriteArrayList<Long>()

    @Volatile private var active: Connection? = null

    override fun open(): BridgeConnection {
        connectAttempts.add(System.nanoTime())
        if (refuseConnections) throw IOException("connection refused")
        val connection = Connection()
        active = connection
        thread(isDaemon = true, name = "fake-bridge") { serve(connection) }
        return connection.clientSide
    }

    /** Appends [count] events to the ring and sends them to a subscribed connection. */
    fun addEvents(count: Int) {
        synchronized(lock) {
            repeat(count) {
                val seq = nextSeq++
                ring.add(seq to event(seq))
            }
        }
        active?.let { pump(it) }
    }

    /** Appends the event that [make] builds from its ring sequence number, and sends it on. */
    fun addEvent(make: (Long) -> NormalizedEvent) {
        synchronized(lock) {
            val seq = nextSeq++
            ring.add(seq to make(seq))
        }
        active?.let { pump(it) }
    }

    /** Removes the events before [seq], as a ring that overwrote them. */
    fun evictBefore(seq: Long) {
        synchronized(lock) { ring.removeAll { it.first < seq } }
    }

    /** Empties the ring and starts the numbers again at 1, as a new ring. */
    fun resetRing() {
        synchronized(lock) {
            ring.clear()
            nextSeq = 1L
        }
    }

    /** Closes the active connection at once, as a bridge process that dies. */
    fun kill() {
        active?.close()
    }

    /** Sends raw bytes on the active connection, for malformed input. */
    fun sendRaw(bytes: ByteArray) {
        val connection = active ?: return
        synchronized(connection) {
            try {
                connection.toClient.output.write(bytes)
            } catch (_: IOException) {
                // The client closed the connection.
            }
        }
    }

    /** Sends one frame on the active connection. */
    fun send(frame: Frame) {
        active?.let { send(it, frame) }
    }

    /** Frames of one type from the client. */
    fun <T : Any> receivedOf(select: (Frame) -> T?): List<T> = received.mapNotNull(select)

    private fun serve(connection: Connection) {
        try {
            while (true) {
                while (readPaused) Thread.sleep(2L)
                val frame = FrameCodec.readFrame(connection.toBridge.input) ?: break
                received.add(frame)
                if (!handle(connection, frame)) break
            }
        } catch (_: IOException) {
            // The connection ended.
        }
        connection.close()
    }

    /** Returns false when the connection must end. */
    private fun handle(connection: Connection, frame: Frame): Boolean {
        val hello = frame.hello
        val subscribe = frame.subscribe
        val command = frame.command
        val write = frame.write_request
        val restore = frame.restore_all
        when {
            hello != null -> {
                if (silentOnHello) return true
                val reject = helloReject
                if (reject != null || hello.api_level !in acceptedApi) {
                    val reason = reject ?: HelloReject.Reason.REASON_API_LEVEL
                    send(connection, Frame(hello_reject = HelloReject(reason = reason)))
                    return false
                }
                val range = synchronized(lock) { ring.firstOrNull()?.first to ring.lastOrNull()?.first }
                send(
                    connection,
                    Frame(
                        hello_ack = HelloAck(
                            bridge_version = "test-bridge",
                            min_api = minApi,
                            max_api = maxApi,
                            session_id = sessionIds.incrementAndGet(),
                            ring_first_seq = range.first,
                            ring_last_seq = range.second,
                            capabilities = listOf("bridge.running"),
                            modem_restarts = modemRestarts,
                            previous_session_end = previousSessionEnd,
                        ),
                    ),
                )
            }
            frame.configure != null -> configureRefusal?.let { send(connection, Frame(command_result = it)) }
            subscribe != null -> {
                val from = subscribe.from_seq
                synchronized(lock) {
                    val oldest = ring.firstOrNull()?.first
                    connection.cursor = from ?: nextSeq
                    connection.gapPending = from != null && from > 0L && oldest != null && from < oldest
                }
                connection.subscribed = true
                pump(connection)
            }
            command != null -> commandAnswer(command)?.let { send(connection, Frame(command_result = it)) }
            write != null -> writeAnswer(write)?.let { send(connection, Frame(write_result = it)) }
            restore != null ->
                send(connection, Frame(restore_report = RestoreReport(request_id = restore.request_id)))
            frame.ring_replay != null -> serveRingReplay(connection, frame.ring_replay!!)
            frame.ring_drain != null ->
                ringDrainAnswer(frame.ring_drain!!).forEach { send(connection, Frame(ring_events = it)) }
            frame.file_read != null ->
                fileReadAnswer(frame.file_read!!)?.let { send(connection, Frame(file_read_result = it)) }
            frame.offline_decode_request != null -> {
                val chunk = frame.offline_decode_request!!
                offlineChunks.add(chunk)
                if (chunk.last) {
                    val all = offlineChunks.toList()
                    offlineChunks.clear()
                    offlineDecodeAnswer(all).forEach { send(connection, Frame(offline_decode_result = it)) }
                }
            }
            frame.ring_clear != null -> {
                val clear = frame.ring_clear!!
                val upTo = if (clear.up_to_seq < 0L) Long.MAX_VALUE else clear.up_to_seq
                synchronized(lock) { ring.removeAll { it.first <= upTo } }
                send(
                    connection,
                    Frame(ext_ack = ExtAck(request_id = clear.request_id, version = 1, status = ExtStatus.EXT_STATUS_OK)),
                )
            }
            frame.snapshot_begin != null -> answerSnapshot(connection, frame.snapshot_begin!!.request_id)
            frame.snapshot_status_request != null ->
                answerSnapshot(connection, frame.snapshot_status_request!!.request_id)
            frame.snapshot_record != null -> {
                val record = frame.snapshot_record!!
                val answer = snapshotRecordAnswer
                if (answer != null) {
                    send(
                        connection,
                        Frame(ext_ack = ExtAck(request_id = record.request_id, version = 1, status = answer)),
                    )
                }
            }
            frame.goodbye != null -> return false
        }
        return true
    }

    /** The status that the bridge answers to a snapshot begin or a status request. */
    @Volatile
    var snapshotState: SnapshotStatus.State = SnapshotStatus.State.STATE_SEALED

    /** The status of the `ExtAck` for a snapshot record. Null: the bridge sends no answer. */
    @Volatile
    var snapshotRecordAnswer: ExtStatus? = ExtStatus.EXT_STATUS_OK

    private fun answerSnapshot(connection: Connection, requestId: Long) {
        send(
            connection,
            Frame(
                snapshot_status = SnapshotStatus(
                    request_id = requestId,
                    version = 1,
                    status = ExtStatus.EXT_STATUS_OK,
                    state = snapshotState,
                    generation = 1L,
                ),
            ),
        )
    }

    /** Answers one ring replay window like the bridge: parts of `batchSize` events, then a last part. */
    private fun serveRingReplay(connection: Connection, replay: RingReplay) {
        val refusal = ringReplayRefusal
        if (refusal != null) {
            send(
                connection,
                Frame(
                    ring_events = RingEvents(
                        request_id = replay.request_id,
                        version = 1,
                        status = refusal,
                        error_code = "refused",
                        last = true,
                    ),
                ),
            )
            return
        }
        val to = if (replay.to_seq < 0L) Long.MAX_VALUE else replay.to_seq
        val (oldest, wanted) = synchronized(lock) {
            ring.firstOrNull()?.first to ring.filter { it.first >= replay.from_seq && it.first <= to }
        }
        wanted.chunked(batchSize).forEach { chunk ->
            val part = RingEvents(
                request_id = replay.request_id,
                version = 1,
                status = ExtStatus.EXT_STATUS_OK,
                events = chunk.map { it.second },
            )
            send(connection, Frame(ring_events = part))
        }
        val missing = if (replay.from_seq > 0L && oldest != null && replay.from_seq < oldest) {
            minOf(oldest, to + 1) - replay.from_seq
        } else {
            0L
        }
        send(
            connection,
            Frame(
                ring_events = RingEvents(
                    request_id = replay.request_id,
                    version = 1,
                    status = ExtStatus.EXT_STATUS_OK,
                    missing = missing,
                    last = true,
                ),
            ),
        )
    }

    private fun pump(connection: Connection) {
        if (!connection.subscribed) return
        synchronized(connection) {
            while (true) {
                val chunk = synchronized(lock) {
                    ring.filter { it.first >= connection.cursor }.take(batchSize)
                }
                val gap = connection.gapPending
                if (chunk.isEmpty() && !gap) return
                val events = ArrayList<NormalizedEvent>()
                if (gap) events.add(gapMarker())
                chunk.forEach { events.add(it.second) }
                val batch = EventBatch(
                    first_seq = chunk.firstOrNull()?.first,
                    last_seq = chunk.lastOrNull()?.first,
                    events = events,
                )
                val body = Frame.ADAPTER.encode(Frame(event_batch = batch))
                val limit = killAfterBatches
                if (limit != null && connection.batchesSent >= limit) {
                    // Half a frame, then the process dies.
                    val size = body.size
                    val prefix = byteArrayOf(0, (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte())
                    try {
                        connection.toClient.output.write(prefix)
                        connection.toClient.output.write(body.copyOf(body.size / 2))
                    } catch (_: IOException) {
                        // The client closed the connection.
                    }
                    killAfterBatches = null
                    connection.close()
                    return
                }
                if (!send(connection, Frame(event_batch = batch))) return
                connection.batchesSent++
                connection.gapPending = false
                chunk.lastOrNull()?.let { connection.cursor = it.first + 1 }
            }
        }
    }

    private fun send(connection: Connection, frame: Frame): Boolean = synchronized(connection) {
        try {
            FrameCodec.writeFrame(connection.toClient.output, frame)
            true
        } catch (_: IOException) {
            false
        }
    }

    inner class Connection {
        val toClient = MemoryPipe(pipeCapacity)
        val toBridge = MemoryPipe(pipeCapacity)

        @Volatile var cursor = 0L

        @Volatile var gapPending = false

        @Volatile var subscribed = false

        var batchesSent = 0

        fun close() {
            toClient.closeWriter()
            toBridge.closeReader()
            if (active === this) active = null
        }

        val clientSide: BridgeConnection = object : BridgeConnection {
            override val input = toClient.input
            override val output = toBridge.output

            override fun close() {
                toClient.closeReader()
                toBridge.closeWriter()
            }
        }
    }

    companion object {
        /** A plain test event. Its `ts_elapsed_ns` holds the ring sequence number. */
        fun event(seq: Long): NormalizedEvent = NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = seq,
            sim = 0,
            source = Source.SOURCE_QMI,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "qualcomm",
        )

        /** The marker that the bridge sends first after a ring gap. */
        fun gapMarker(): NormalizedEvent = NormalizedEvent(
            seq = 0L,
            ts_elapsed_ns = 0L,
            sim = -1,
            source = Source.SOURCE_BRIDGE,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "qualcomm",
            monitoring_gap = MonitoringGap(reason = MonitoringGap.Reason.REASON_RING_OVERFLOW),
        )
    }
}
