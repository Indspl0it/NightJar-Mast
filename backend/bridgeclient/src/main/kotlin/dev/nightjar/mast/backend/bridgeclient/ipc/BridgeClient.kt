package dev.nightjar.mast.backend.bridgeclient.ipc

import dev.nightjar.mast.contract.ipc.FrameCodec
import dev.nightjar.mast.contract.ipc.IpcConstants
import dev.nightjar.mast.contract.ipc.IpcProtocol
import dev.nightjar.mast.contract.ipc.IpcProtocolException
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.BackupRequest
import nightjar.contract.v1.BackupResult
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.Configure
import nightjar.contract.v1.EventBatch
import nightjar.contract.v1.ExtAck
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.FirewallCommand
import nightjar.contract.v1.FirewallResult
import nightjar.contract.v1.Frame
import nightjar.contract.v1.Goodbye
import nightjar.contract.v1.Health
import nightjar.contract.v1.Hello
import nightjar.contract.v1.HelloAck
import nightjar.contract.v1.HelloReject
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.FileRead
import nightjar.contract.v1.FileReadResult
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.OfflineDecodeRequest
import nightjar.contract.v1.OfflineDecodeResult
import nightjar.contract.v1.PayloadChunk
import nightjar.contract.v1.QmdlChunk
import nightjar.contract.v1.QmdlWindowRequest
import nightjar.contract.v1.RawBatch
import nightjar.contract.v1.ModuleRequest
import nightjar.contract.v1.ModuleResult
import nightjar.contract.v1.RawFrameRead
import nightjar.contract.v1.RawFrameReadResult
import nightjar.contract.v1.RestoreAll
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.SnapshotBegin
import nightjar.contract.v1.SnapshotRecord
import nightjar.contract.v1.SnapshotStatus
import nightjar.contract.v1.SnapshotStatusRequest
import nightjar.contract.v1.SystemCommand
import nightjar.contract.v1.SystemCommandResult
import nightjar.contract.v1.RingClear
import nightjar.contract.v1.RingDrain
import nightjar.contract.v1.RingEvents
import nightjar.contract.v1.RingReplay
import nightjar.contract.v1.Source
import nightjar.contract.v1.StreamKind
import nightjar.contract.v1.Subscribe
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * Client of the root bridge: connects, does the set-up, receives events and sends requests.
 *
 * On each connection the client sends `Hello`, checks the API level range in `HelloAck`, then
 * sends `Configure` and `Subscribe` (events and health, with the mask set of the
 * current mode). A bridge whose range does not include the app API level is refused with reason
 * [BridgeReasons.API_MISMATCH].
 *
 * Resume: the client acknowledges each `EventBatch` after it handed on all its events, and the
 * next connection asks for the event after the last acknowledged one. See [EventCursor]. The
 * resume point is kept in [cursorStore], so a new app process also resumes without duplicates.
 *
 * No periodic check-in: the client sends no heartbeat and never ends a quiet connection. A bridge
 * that dies closes the socket, and the reader sees the end of the stream at once. A bridge that
 * hangs is found by the time limit of each command and write.
 *
 * When the connection ends, [health] changes to [BridgeState.DOWN] at once, and the client waits
 * for an event that can bring the bridge back: [reconnectNow] (the watchdog calls it after it
 * starts the bridge) or an element of [connectTriggers] (boot, user unlock, the screen turning on
 * after the OEM freezer thawed the process). It has no retry timer and no backoff.
 * While no connection is up, no
 * command, write or restore goes out: the client never touches the radio while the bridge is
 * down.
 *
 * Unknown stays unknown: [health] starts as [BridgeState.UNKNOWN], and bridge values are null
 * until the bridge sends them.
 *
 * Bounds: every frame is limited to IpcConstants.MAX_FRAME_BYTES in both directions, the send
 * queue and the event queue have fixed sizes, and the number of waiting requests is limited.
 *
 * @param transport Opens connections. Production uses [LocalSocketTransport].
 * @param configSource Session values for each connection.
 * @param ioDispatcher Dispatcher for the blocking socket reads and writes.
 * @param elapsedNanos Elapsed-realtime clock for frame and marker timestamps.
 * @param timings Time limits. The defaults follow the protocol.
 * @param wallMillis Wall clock for the display time of markers that the client makes.
 * @param monotonicNanos Monotonic clock for the time limits.
 * @param cursorStore Keeps the resume point across app processes.
 * @param connectTriggers Events that can bring the bridge back. Each element acts like [reconnectNow].
 * @param restartLedger Counts each modem restart once. At each connection the client compares the
 *   restart record in `HelloAck` with it, and makes the events of the restarts that the event
 *   stream cannot carry (a new event ring, or no resume point). Every `ModemCrash` event passes it.
 */
class BridgeClient(
    private val transport: BridgeTransport,
    private val configSource: BridgeSessionConfigSource,
    private val ioDispatcher: CoroutineDispatcher,
    private val elapsedNanos: () -> Long,
    private val timings: BridgeClientTimings = BridgeClientTimings(),
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val cursorStore: CursorStore = CursorStore.NONE,
    private val connectTriggers: Flow<Unit> = emptyFlow(),
    private val restartLedger: ModemRestartLedger = ModemRestartLedger(),
) : BridgeRequests {

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lock = Any()

    /**
     * The read lane of the bridge. The bridge runs one modem read at a time and refuses a read that
     * comes while another one runs (`read_busy`). Reads from many callers at start went out together
     * and most were refused, so reads wait here for their turn. A wait takes no thread, and the
     * timeout of the read starts when it goes out. A read that ends in a time-out still frees the
     * lane: the bridge answers a time-out at once and its thread ends on its own.
     */
    private val readLane = Mutex()
    private var runJob: Job? = null
    private var stopSignal: CompletableDeferred<Unit>? = null
    private val random = SecureRandom()
    private val requestIds = AtomicLong(0L)

    @Volatile
    private var current: Session? = null

    // The fields below are used by one session at a time. Sessions run one after the other, and
    // each one ends before the next one starts.
    private val cursor = EventCursor()
    private var clientMarkerSeq = 0L
    private var cursorLoaded = false
    private var lastUpEndElapsedNs: Long? = null

    private val healthState = MutableStateFlow(BridgeHealth.INITIAL)

    /** Ends the wait between attempts ([reconnectNow], a connect trigger, [stop]). Holds at most one wake. */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Bridge status. It changes to [BridgeState.DOWN] at once when a connection ends. */
    val health: StateFlow<BridgeHealth> = healthState.asStateFlow()

    private val statsState = MutableStateFlow(BridgeClientStats())

    /** Client counters. */
    val stats: StateFlow<BridgeClientStats> = statsState.asStateFlow()

    private val batches = Channel<Delivery>(
        capacity = EVENT_QUEUE_BATCHES,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = ::dropped,
    )

    /**
     * Normalized events from the bridge, in bridge order, with `MonitoringGap` markers in place.
     *
     * Use one collector for the life of the client. Two collectors would each get only a part of
     * the events.
     *
     * Event batches go into their own queue of [EVENT_QUEUE_BATCHES] batches, apart from the
     * replies of requests: the reader hands each reply to its waiter at once and never needs the
     * collector for it. The reader never waits for the collector: when the queue is full, the
     * oldest batch goes and its events are counted in [BridgeClientStats.droppedByClient]. Replies
     * so always arrive, and the memory of the queue stays bounded.
     */
    val events: Flow<NormalizedEvent> = flow {
        for (delivery in batches) {
            for (event in delivery.events) emit(event)
        }
    }

    /**
     * Ends the wait before the next connection attempt, so the loop tries again at once. The wait
     * has no end without it, so every event that can bring the bridge back calls it. Use it
     * when the reason for a wait is gone, for example after the OEM freezer thawed the process or
     * after the bridge was started. It does nothing while a connection is up or the loop is not
     * started, and at most one wait ends per call. Never blocks.
     */
    fun reconnectNow() {
        wake.trySend(Unit)
    }

    private val unsolicitedRestoreState = MutableSharedFlow<RestoreReport>(
        replay = 1,
        extraBufferCapacity = UNSOLICITED_RESTORE_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Restore reports that the bridge sends with request ID 0 right after a session starts: it
     * restored open journal entries of an earlier run. The flow keeps the newest report for a
     * collector that starts later, so a report that came before the collector is not lost. A
     * collector that starts again can see the same report again.
     */
    override val unsolicitedRestoreReports: Flow<RestoreReport> = unsolicitedRestoreState.asSharedFlow()

    private val rawState = MutableSharedFlow<RawBatch>(
        extraBufferCapacity = RAW_QUEUE_BATCHES,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Raw research batches from the bridge: debug strings, encrypted-log metadata and structured
     * indications. The bridge sends them only in research mode (see [subscribeFrame]).
     *
     * The flow is hot and has no replay. A slow collector loses the oldest batches: the raw
     * streams are for display, so they never hold up the event stream or the reader. The records
     * can hold identifiers; a collector masks them before it shows or stores them.
     */
    val rawBatches: SharedFlow<RawBatch> = rawState.asSharedFlow()

    /** Starts the connection loop. A second call while the loop runs does nothing. */
    fun start() {
        synchronized(lock) {
            if (runJob?.isActive == true) return
            val signal = CompletableDeferred<Unit>()
            stopSignal = signal
            runJob = scope.launch {
                val triggers = launch { connectTriggers.collect { reconnectNow() } }
                try {
                    runLoop(signal)
                } finally {
                    triggers.cancel()
                }
            }
        }
    }

    /**
     * Stops the connection loop. The client sends `Goodbye` when a connection is up, and every
     * waiting request gets [BridgeReply.Unknown]. [start] can start the loop again.
     */
    suspend fun stop() {
        val job: Job
        val signal: CompletableDeferred<Unit>?
        synchronized(lock) {
            job = runJob ?: return
            signal = stopSignal
            runJob = null
            stopSignal = null
        }
        signal?.complete(Unit)
        wake.trySend(Unit)
        current?.end(End(BridgeState.STOPPED, BridgeReasons.STOPPED, GOODBYE_SHUTDOWN))
        if (withTimeoutOrNull(STOP_GRACE_MS) { job.join() } == null) job.cancelAndJoin()
        healthState.value = BridgeHealth(BridgeState.STOPPED, BridgeReasons.STOPPED)
    }

    override suspend fun sendCommand(
        kind: Command.Kind,
        payload: ByteString,
        timeoutMs: Long,
        readOnly: Boolean,
    ): BridgeReply<CommandResult> {
        if (kind == Command.Kind.KIND_UNSPECIFIED) return BridgeReply.NotSent(BridgeReplyReasons.UNKNOWN_KIND)
        val session = sessionIn(Phase.UP) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        if (payload.size > MAX_JOINED_PAYLOAD_BYTES) return BridgeReply.NotSent(BridgeReplyReasons.FRAME_TOO_LARGE)
        val limitMs = if (timeoutMs <= 0L) timings.defaultCommandTimeoutMs else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val command = Command(
            id = id,
            kind = kind,
            payload = payload,
            timeout_ms = limitMs.toInt(),
            read_only = readOnly,
        )
        val frames = if (payload.size > CHUNK_THRESHOLD_BYTES) chunkFrames(command) else listOf(Frame(command = command))
        try {
            return if (kind in SERIAL_READ_KINDS) {
                readLane.withLock {
                    exchangeFrames(session, session.commands, id, BridgeReplyReasons.TOO_MANY_PENDING, frames, limitMs)
                }
            } else {
                exchangeFrames(session, session.commands, id, BridgeReplyReasons.TOO_MANY_PENDING, frames, limitMs)
            }
        } finally {
            // Parts of an answer that came too late or was cut off are not kept.
            session.commandParts.remove(id)
        }
    }

    /**
     * Splits a command with a large payload into parts. All parts have the same ID and go out in
     * order. The last part has the joined size and the SHA-256 of the joined payload.
     */
    private fun chunkFrames(command: Command): List<Frame> {
        val payload = command.payload
        val total = payload.size
        val sha = payload.sha256()
        val count = (total + CHUNK_PART_BYTES - 1) / CHUNK_PART_BYTES
        return List(count) { index ->
            val start = index * CHUNK_PART_BYTES
            val last = index == count - 1
            val part = PayloadChunk(
                index = index,
                last = last,
                total_bytes = if (last) total.toLong() else 0L,
                sha256 = if (last) sha else ByteString.EMPTY,
            )
            Frame(command = command.copy(payload = payload.substring(start, minOf(start + CHUNK_PART_BYTES, total)), chunk = part))
        }
    }

    override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> {
        if (request.txn_id == 0L) return BridgeReply.NotSent(BridgeReplyReasons.NO_TXN)
        val session = sessionIn(Phase.UP) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_WRITE_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val frame = Frame(write_request = request)
        return exchange(session, session.writes, request.txn_id, BridgeReplyReasons.TXN_PENDING, frame, limitMs)
    }

    override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> {
        // The bridge accepts RestoreAll in every phase after HelloAck.
        val session = sessionIn(Phase.ACKED) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_RESTORE_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val frame = Frame(restore_all = RestoreAll(request_id = id))
        return exchange(session, session.restores, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, limitMs)
    }

    override suspend fun sendBackup(request: BackupRequest, timeoutMs: Long): BridgeReply<BackupResult> {
        // The bridge runs a backup only after the complete set-up.
        val session = sessionIn(Phase.UP) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_BACKUP_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val frame = Frame(backup_request = request.copy(request_id = id))
        return exchange(session, session.backups, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, limitMs)
    }

    override suspend fun sendFirewall(command: FirewallCommand, timeoutMs: Long): BridgeReply<FirewallResult> {
        val changes = command.op != FirewallCommand.Op.OP_LIST
        if (changes && command.txn_id == 0L) return BridgeReply.NotSent(BridgeReplyReasons.NO_TXN)
        // A replace changes state: it needs a complete set-up. A list only reads and a clear puts
        // back the stock firewall, so both go out after HelloAck.
        val replace = command.op == FirewallCommand.Op.OP_REPLACE
        val session = sessionIn(if (replace) Phase.UP else Phase.ACKED)
            ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_FIREWALL_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val frame = Frame(firewall_command = command.copy(request_id = id))
        return exchange(session, session.firewalls, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, limitMs)
    }

    override suspend fun sendModule(request: ModuleRequest, timeoutMs: Long): BridgeReply<ModuleResult> {
        // The bridge serves module requests only after the complete set-up.
        val session = sessionIn(Phase.UP) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_MODULE_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val frame = Frame(module_request = request.copy(request_id = id))
        return exchange(session, session.modules, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, limitMs)
    }

    override suspend fun sendSystemCommand(command: SystemCommand, timeoutMs: Long): BridgeReply<SystemCommandResult> {
        if (command.txn_id == 0L) return BridgeReply.NotSent(BridgeReplyReasons.NO_TXN)
        // A system command changes device state: it needs the complete set-up.
        val session = sessionIn(Phase.UP) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_SYSTEM_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val frame = Frame(system_command = command.copy(request_id = id, version = SYSTEM_COMMAND_VERSION))
        return exchange(session, session.systemCommands, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, limitMs)
    }

    override suspend fun sendRawFrameRead(
        request: RawFrameRead,
        timeoutMs: Long,
    ): BridgeReply<RawFrameReadResult> {
        // A read of the raw data ring only reads, so it goes out after HelloAck.
        val session = sessionIn(Phase.ACKED) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_RAW_READ_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val deadline = monotonicNanos() + limitMs * NANOS_PER_MS
        val refs = request.raw_refs.distinct()
        val answered = HashMap<Long, RawFrameReadResult.Item>()
        var remaining = refs
        var first: RawFrameReadResult? = null
        // The bridge answers as many references as fit in its byte budget. Each next round asks
        // for the references without an item. A round follows a reply: it is no retry and has no
        // timer. The loop ends at once when a reply has no new item, so every round answers at
        // least one reference.
        while (first == null || remaining.isNotEmpty()) {
            val roundMs = if (first == null) limitMs else (deadline - monotonicNanos()) / NANOS_PER_MS
            if (roundMs <= 0L) return BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)
            val id = nextRequestId()
            val frame = Frame(raw_frame_read = request.copy(request_id = id, raw_refs = remaining))
            val reply = exchange(session, session.rawReads, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, roundMs)
            if (reply !is BridgeReply.Answered) return reply
            val result = reply.value
            if (result.status != ExtStatus.EXT_STATUS_OK) return reply
            if (first == null) first = result
            val asked = remaining.toHashSet()
            val fresh = result.items.filter { it.raw_ref in asked && it.raw_ref !in answered }
            if (fresh.isEmpty()) break
            fresh.forEach { answered[it.raw_ref] = it }
            remaining = remaining.filter { it !in answered }
        }
        val head = first ?: return BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)
        // A reference that no reply answered has no frame in the bridge for this client: not found.
        val items = refs.map {
            answered[it] ?: RawFrameReadResult.Item(raw_ref = it, status = ExtStatus.EXT_STATUS_NOT_FOUND)
        }
        return BridgeReply.Answered(head.copy(items = items))
    }

    override suspend fun sendQmdlWindow(
        request: QmdlWindowRequest,
        timeoutMs: Long,
    ): BridgeReply<List<QmdlChunk>> {
        // A modem log window only reads the raw data ring, so it goes out after HelloAck.
        val session = sessionIn(Phase.ACKED) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_QMDL_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val frame = Frame(qmdl_window_request = request.copy(request_id = id))
        try {
            return exchange(session, session.qmdls, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, limitMs)
        } finally {
            // Chunks of an answer that came too late or was cut off are not kept.
            session.qmdlParts.remove(id)
        }
    }

    override suspend fun sendRingReplay(
        request: RingReplay,
        timeoutMs: Long,
        onEvents: suspend (List<NormalizedEvent>) -> Unit,
    ): BridgeReply<RingEvents> {
        // The bridge serves a ring replay only after the complete set-up.
        val session = sessionIn(Phase.UP) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val waitMs = if (timeoutMs <= 0L) RING_WINDOW_WAIT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        if (session.activeReplays.incrementAndGet() > MAX_PENDING_RING_REPLAY) {
            session.activeReplays.decrementAndGet()
            return BridgeReply.NotSent(BridgeReplyReasons.TOO_MANY_PENDING)
        }
        try {
            return replayInWindows(session, request, waitMs, onEvents)
        } finally {
            session.activeReplays.decrementAndGet()
        }
    }

    /**
     * Replays the ring one window of [RING_WINDOW_SEQS] sequence numbers at a time. A window is
     * asked for only after the consumer took the events of the one before, so a slow consumer
     * holds back the replay and nothing else: the reader never waits for it, and live event
     * batches keep flowing. The window size also bounds the events held in memory.
     *
     * The range ends at the newest sequence number that the client knows (the ring end in
     * `HelloAck`, or a later batch) and at `to_seq`. Later events reach the consumer through the
     * live stream.
     */
    private suspend fun replayInWindows(
        session: Session,
        request: RingReplay,
        waitMs: Long,
        onEvents: suspend (List<NormalizedEvent>) -> Unit,
    ): BridgeReply<RingEvents> {
        val newest = session.newestRingSeq
        val unsignedTo = if (request.to_seq < 0L) Long.MAX_VALUE else request.to_seq
        // Zero, or a number below zero that no ring has, means "from the oldest".
        var from = if (request.from_seq <= 0L) maxOf(1L, session.firstRingSeq ?: 1L) else request.from_seq
        val end = if (newest == null) 0L else minOf(unsignedTo, newest)
        var missing = 0L
        while (from <= end) {
            val to = if (end - from >= RING_WINDOW_SEQS) from + RING_WINDOW_SEQS - 1 else end
            val reply = replayWindow(session, request, from, to, waitMs, onEvents)
            if (reply !is BridgeReply.Answered) return reply
            val last = reply.value
            if (last.status != ExtStatus.EXT_STATUS_OK) return reply
            missing += last.missing
            from = to + 1
        }
        return BridgeReply.Answered(
            RingEvents(version = 1, status = ExtStatus.EXT_STATUS_OK, missing = missing, last = true),
        )
    }

    /** One window. The answer is its last part, or an error part, or why there is none. */
    private suspend fun replayWindow(
        session: Session,
        request: RingReplay,
        from: Long,
        to: Long,
        waitMs: Long,
        onEvents: suspend (List<NormalizedEvent>) -> Unit,
    ): BridgeReply<RingEvents> {
        val id = nextRequestId()
        // The window size bounds what the reader can add, so the reader never has to wait.
        val parts = Channel<RingEvents>(Channel.UNLIMITED)
        session.ringReplays[id] = parts
        try {
            val problem = session.enqueue(Frame(ring_replay = request.copy(request_id = id, from_seq = from, to_seq = to)))
            if (problem != null) return BridgeReply.NotSent(problem)
            while (true) {
                // The wait is for the bridge only. The time in [onEvents] is not part of it, so a slow
                // consumer never makes the replay time out.
                val received = withTimeoutOrNull(waitMs) { parts.receiveCatching() }
                    ?: return BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)
                val part = received.getOrNull() ?: return BridgeReply.Unknown(BridgeReplyReasons.CONNECTION_LOST)
                if (part.last || part.status != ExtStatus.EXT_STATUS_OK) return BridgeReply.Answered(part)
                onEvents(part.events)
            }
        } finally {
            session.ringReplays.remove(id)
            parts.close()
        }
    }

    override suspend fun sendRingDrain(
        request: RingDrain,
        timeoutMs: Long,
        onEvents: suspend (List<NormalizedEvent>) -> Unit,
    ): BridgeReply<RingEvents> {
        // A drain reads the events of the crash snapshots: it only reads, so it goes out after HelloAck.
        val session = sessionIn(Phase.ACKED) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val waitMs = if (timeoutMs <= 0L) RING_WINDOW_WAIT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val parts = Channel<RingEvents>(Channel.UNLIMITED)
        session.ringReplays[id] = parts
        try {
            val problem = session.enqueue(Frame(ring_drain = request.copy(request_id = id, version = 1)))
            if (problem != null) return BridgeReply.NotSent(problem)
            while (true) {
                val received = withTimeoutOrNull(waitMs) { parts.receiveCatching() }
                    ?: return BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)
                val part = received.getOrNull() ?: return BridgeReply.Unknown(BridgeReplyReasons.CONNECTION_LOST)
                if (part.last || part.status != ExtStatus.EXT_STATUS_OK) return BridgeReply.Answered(part)
                onEvents(part.events)
            }
        } finally {
            session.ringReplays.remove(id)
            parts.close()
        }
    }

    override suspend fun sendFileRead(request: FileRead, timeoutMs: Long): BridgeReply<FileReadResult> {
        // A file read only reads, so it goes out after HelloAck.
        val session = sessionIn(Phase.ACKED) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_FILE_READ_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val frame = Frame(file_read = request.copy(request_id = id, version = 1))
        return exchange(session, session.fileReads, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, limitMs)
    }

    override suspend fun sendOfflineDecode(
        format: OfflineDecodeRequest.Format,
        chunks: Flow<ByteString>,
        timeoutMs: Long,
        onResult: suspend (OfflineDecodeResult) -> Unit,
    ): BridgeReply<OfflineDecodeResult> {
        // The bridge decodes without the radio and only reads what the app sends: after HelloAck.
        val session = sessionIn(Phase.ACKED) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val waitMs = if (timeoutMs <= 0L) OFFLINE_DECODE_WAIT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        if (session.offlineDecodes.size >= MAX_PENDING_OFFLINE_DECODE) {
            return BridgeReply.NotSent(BridgeReplyReasons.TOO_MANY_PENDING)
        }
        val id = nextRequestId()
        val parts = Channel<OfflineDecodeResult>(Channel.UNLIMITED)
        if (session.offlineDecodes.putIfAbsent(id, parts) != null) {
            return BridgeReply.NotSent(BridgeReplyReasons.TOO_MANY_PENDING)
        }
        try {
            val sender = OfflineChunkSender(session, id, format)
            val problem = sender.sendAll(chunks)
            if (problem != null) return BridgeReply.NotSent(problem)
            while (true) {
                val received = withTimeoutOrNull(waitMs) { parts.receiveCatching() }
                    ?: return BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)
                val part = received.getOrNull() ?: return BridgeReply.Unknown(BridgeReplyReasons.CONNECTION_LOST)
                onResult(part)
                if (part.last || part.status != ExtStatus.EXT_STATUS_OK) return BridgeReply.Answered(part)
            }
        } finally {
            session.offlineDecodes.remove(id)
            parts.close()
        }
    }

    /**
     * Sends the pieces of an imported file as request frames in order, each below the frame limit.
     * It holds one piece back, so the last frame can carry `last`. An empty file gives one empty
     * last frame. Returns the reason a frame did not go out, or null.
     */
    private class OfflineChunkSender(
        private val session: Session,
        private val id: Long,
        private val format: OfflineDecodeRequest.Format,
    ) {
        private var index = 0
        private var held: ByteString? = null
        private var problem: String? = null

        suspend fun sendAll(chunks: Flow<ByteString>): String? {
            chunks.collect { piece ->
                var rest = piece
                while (rest.size > OFFLINE_DECODE_CHUNK_BYTES && problem == null) {
                    flush(last = false)
                    held = rest.substring(0, OFFLINE_DECODE_CHUNK_BYTES)
                    rest = rest.substring(OFFLINE_DECODE_CHUNK_BYTES)
                }
                if (rest.size > 0 && problem == null) {
                    flush(last = false)
                    held = rest
                }
            }
            if (problem == null) flush(last = true)
            return problem
        }

        private suspend fun flush(last: Boolean) {
            val data = held
            if (data == null && !last) return
            held = null
            val frame = Frame(
                offline_decode_request = OfflineDecodeRequest(
                    request_id = id,
                    version = 1,
                    format = format,
                    index = index++,
                    data_ = data ?: ByteString.EMPTY,
                    last = last,
                ),
            )
            problem = session.enqueueWait(frame)
        }
    }

    override suspend fun sendRingClear(request: RingClear, timeoutMs: Long): BridgeReply<ExtAck> {
        val session = sessionIn(Phase.UP) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_RING_CLEAR_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val frame = Frame(ring_clear = request.copy(request_id = id))
        return exchange(session, session.ringClears, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, limitMs)
    }

    override suspend fun sendSnapshotBegin(request: SnapshotBegin, timeoutMs: Long): BridgeReply<SnapshotStatus> {
        val session = sessionIn(Phase.UP) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_SNAPSHOT_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val frame = Frame(snapshot_begin = request.copy(request_id = id, version = SNAPSHOT_VERSION))
        return exchange(session, session.snapshots, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, limitMs)
    }

    override suspend fun sendSnapshotRecord(request: SnapshotRecord, timeoutMs: Long): BridgeReply<ExtAck> {
        val session = sessionIn(Phase.UP) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_SNAPSHOT_RECORD_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val frame = Frame(snapshot_record = request.copy(request_id = id, version = SNAPSHOT_VERSION))
        return exchange(session, session.snapshotRecords, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, limitMs)
    }

    override suspend fun sendSnapshotStatus(timeoutMs: Long): BridgeReply<SnapshotStatus> {
        val session = sessionIn(Phase.UP) ?: return BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val limitMs = if (timeoutMs <= 0L) DEFAULT_SNAPSHOT_RECORD_TIMEOUT_MS else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)
        val id = nextRequestId()
        val frame = Frame(
            snapshot_status_request = SnapshotStatusRequest(request_id = id, version = SNAPSHOT_VERSION),
        )
        return exchange(session, session.snapshots, id, BridgeReplyReasons.TOO_MANY_PENDING, frame, limitMs)
    }

    /** The current session when it reached [minimum], else null. */
    private fun sessionIn(minimum: Phase): Session? {
        val session = current ?: return null
        if (session.ended.isCompleted || session.phase < minimum) return null
        return session
    }

    /** Request identifiers start at 1 and never are 0. */
    private fun nextRequestId(): Long {
        while (true) {
            val id = requestIds.incrementAndGet()
            if (id != 0L) return id
        }
    }

    private suspend fun <T> exchange(
        session: Session,
        registry: PendingReplies<BridgeReply<T>>,
        key: Long,
        duplicateReason: String,
        frame: Frame,
        limitMs: Long,
    ): BridgeReply<T> = exchangeFrames(session, registry, key, duplicateReason, listOf(frame), limitMs)

    /** Like [exchange], for a request that goes out as several frames, in order. */
    private suspend fun <T> exchangeFrames(
        session: Session,
        registry: PendingReplies<BridgeReply<T>>,
        key: Long,
        duplicateReason: String,
        frames: List<Frame>,
        limitMs: Long,
    ): BridgeReply<T> {
        val registration = registry.register(key, duplicateReason)
        val deferred = registration.deferred
            ?: return BridgeReply.NotSent(registration.refusal ?: BridgeReplyReasons.NOT_CONNECTED)
        try {
            val problem = frames.firstNotNullOfOrNull { session.enqueue(it) }
            if (problem != null) {
                // Not queued, so not sent. When the session closed meanwhile, closeAll already
                // answered the deferred.
                return if (registry.remove(key, deferred)) BridgeReply.NotSent(problem) else deferred.await()
            }
            val answer = withTimeoutOrNull(limitMs + timings.replyGraceMs) { deferred.await() }
            if (answer != null) return answer
            // The answer can arrive between the timeout and the removal. Use it then.
            val removed = registry.remove(key, deferred)
            return if (removed) BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT) else deferred.await()
        } catch (e: CancellationException) {
            registry.remove(key, deferred)
            throw e
        }
    }

    private suspend fun runLoop(signal: CompletableDeferred<Unit>) {
        while (!signal.isCompleted) {
            val outcome = try {
                runOneSession(signal)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // An unexpected failure ends this attempt only. The loop waits for the next event.
                SessionOutcome(BridgeState.DOWN, BridgeReasons.CLIENT_ERROR, null)
            }
            if (outcome.state == BridgeState.STOPPED || signal.isCompleted) return
            healthState.update {
                it.copy(
                    state = outcome.state,
                    reason = outcome.reason,
                    sessionId = null,
                    capabilities = emptyList(),
                    status = null,
                )
            }
            // A wake that came while a connection was up was dropped before DOWN went out (see
            // runSession). A wake that came during an attempt that failed is not old: the caller
            // has just started the bridge, so the wait ends at once and the next attempt runs.
            // The stop signal is checked again after that: stop() completes it before it wakes.
            if (signal.isCompleted) return
            wake.receive()
        }
    }

    private suspend fun runOneSession(signal: CompletableDeferred<Unit>): SessionOutcome {
        healthState.update { it.copy(state = BridgeState.CONNECTING, reason = null) }
        val config = try {
            configSource.current()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // A failing source must not end the loop. The values are then not ready.
            null
        } ?: return SessionOutcome(BridgeState.DOWN, BridgeReasons.CONFIG_UNAVAILABLE, null)
        config.problem()?.let { return SessionOutcome(BridgeState.REFUSED, it, null) }
        val connection = try {
            withContext(ioDispatcher) { transport.open() }
        } catch (e: UntrustedBridgeException) {
            return SessionOutcome(BridgeState.DOWN, BridgeReasons.BRIDGE_NOT_VERIFIED, null)
        } catch (e: IOException) {
            return SessionOutcome(BridgeState.DOWN, BridgeReasons.CONNECT_FAILED, null)
        } catch (e: SecurityException) {
            return SessionOutcome(BridgeState.DOWN, BridgeReasons.CONNECT_FAILED, null)
        }
        val session = Session(connection)
        current = session
        // stop() completes the signal first and then reads current. This check after the write
        // of current makes sure that one of the two sides ends the session.
        if (signal.isCompleted) session.end(End(BridgeState.STOPPED, BridgeReasons.STOPPED, GOODBYE_SHUTDOWN))
        try {
            return coroutineScope { runSession(this, session, config) }
        } finally {
            if (current === session) current = null
            session.close()
        }
    }

    private suspend fun runSession(
        sessionScope: CoroutineScope,
        session: Session,
        config: BridgeSessionConfig,
    ): SessionOutcome {
        val writer = sessionScope.launch(ioDispatcher) { writeLoop(sessionScope, session) }
        sessionScope.launch(ioDispatcher) { readLoop(sessionScope, session, config) }
        sessionScope.launch { handshakeTimer(session) }
        session.enqueue(helloFrame(config))?.let { problem ->
            session.end(End(BridgeState.DOWN, problem, null))
        }
        val end = try {
            session.ended.await()
        } catch (e: CancellationException) {
            // The reader can wait in a blocking read. Closing the connection ends that read, so
            // the scope can finish.
            session.close()
            throw e
        }
        val upSince = session.upSinceNanos
        val upForMs = upSince?.let { (monotonicNanos() - it) / NANOS_PER_MS }
        if (upSince != null) lastUpEndElapsedNs = elapsedNanos()
        // A wake that came while the connection was up is old: drop it before DOWN is visible. A
        // caller that sees DOWN and then calls reconnectNow must not lose its wake.
        if (upSince != null) wake.tryReceive()
        // DOWN goes out before the clean-up, so subscribers see it at once.
        healthState.update {
            it.copy(
                state = end.state,
                reason = end.reason,
                sessionId = null,
                capabilities = emptyList(),
                status = null,
            )
        }
        val goodbye = end.goodbye
        if (goodbye != null) {
            session.enqueue(Frame(goodbye = Goodbye(reason = goodbye)))
            session.outbound.close()
            withTimeoutOrNull(GOODBYE_FLUSH_MS) { writer.join() }
        }
        session.close()
        sessionScope.coroutineContext.cancelChildren()
        return SessionOutcome(end.state, end.reason, upForMs)
    }

    private suspend fun writeLoop(sessionScope: CoroutineScope, session: Session) {
        try {
            while (true) {
                val bytes = session.outbound.receiveCatching().getOrNull() ?: break
                // Blocking write on the IO dispatcher. A timer that runs only during the write
                // ends the connection when the write takes longer than its time limit, and the
                // close unblocks it. No timer runs while nothing is written.
                val limit = sessionScope.launch {
                    delay(timings.writeTimeoutMs)
                    session.end(End(BridgeState.DOWN, BridgeReasons.WRITE_TIMEOUT, null))
                }
                try {
                    FrameCodec.writeFrameBytes(session.connection.output, bytes)
                } finally {
                    limit.cancel()
                }
            }
        } catch (e: IOException) {
            session.end(End(BridgeState.DOWN, BridgeReasons.SOCKET_CLOSED, null))
        }
    }

    private suspend fun readLoop(sessionScope: CoroutineScope, session: Session, config: BridgeSessionConfig) {
        try {
            while (!session.ended.isCompleted) {
                val frame = FrameCodec.readFrame(session.connection.input)
                if (frame == null) {
                    session.end(End(BridgeState.DOWN, BridgeReasons.SOCKET_CLOSED, null))
                    return
                }
                onFrame(sessionScope, session, config, frame)
            }
        } catch (e: IpcProtocolException) {
            val end = when (e.reason) {
                IpcProtocolException.Reason.FRAME_TOO_LARGE ->
                    End(BridgeState.DOWN, BridgeReasons.FRAME_TOO_LARGE, GOODBYE_FRAME_TOO_LARGE)
                IpcProtocolException.Reason.MALFORMED ->
                    End(BridgeState.DOWN, BridgeReasons.MALFORMED_FRAME, GOODBYE_MALFORMED)
                // The stream ended inside a frame: the bridge closed the connection.
                IpcProtocolException.Reason.TRUNCATED ->
                    End(BridgeState.DOWN, BridgeReasons.SOCKET_CLOSED, null)
            }
            session.end(end)
        } catch (e: IOException) {
            session.end(End(BridgeState.DOWN, BridgeReasons.SOCKET_CLOSED, null))
        }
    }

    private suspend fun onFrame(
        sessionScope: CoroutineScope,
        session: Session,
        config: BridgeSessionConfig,
        frame: Frame,
    ) {
        val goodbye = frame.goodbye
        val reject = frame.hello_reject
        val ack = frame.hello_ack
        val batch = frame.event_batch
        val health = frame.health
        val commandResult = frame.command_result
        val writeResult = frame.write_result
        val restoreReport = frame.restore_report
        val backupResult = frame.backup_result
        val firewallResult = frame.firewall_result
        val rawBatch = frame.raw_batch
        val rawReadResult = frame.raw_frame_read_result
        val moduleResult = frame.module_result
        val systemResult = frame.system_command_result
        val qmdlChunk = frame.qmdl_chunk
        val ringEvents = frame.ring_events
        val fileReadResult = frame.file_read_result
        val offlineDecodeResult = frame.offline_decode_result
        val extAck = frame.ext_ack
        val snapshotStatus = frame.snapshot_status
        when {
            goodbye != null ->
                session.end(End(BridgeState.DOWN, BridgeReasons.GOODBYE_PREFIX + sanitizeCode(goodbye.reason), null))
            // Optional: an older bridge may still send it. It needs no answer.
            frame.heartbeat != null -> Unit
            reject != null -> onHelloReject(session, reject)
            ack != null ->
                if (session.phase == Phase.HELLO) onHelloAck(sessionScope, session, config, ack) else countIgnored()
            session.phase == Phase.HELLO ->
                session.end(End(BridgeState.DOWN, BridgeReasons.PROTOCOL_ERROR, GOODBYE_OUT_OF_ORDER))
            batch != null -> onBatch(session, batch)
            health != null -> onHealth(session, health)
            commandResult != null -> onCommandResult(session, commandResult)
            writeResult != null ->
                if (!session.writes.complete(writeResult.txn_id, BridgeReply.Answered(writeResult))) countLate()
            // Request ID 0 is a report that the bridge sends on its own after the session starts: no
            // RestoreAll waits for it.
            restoreReport != null && restoreReport.request_id == 0L -> unsolicitedRestoreState.tryEmit(restoreReport)
            restoreReport != null ->
                if (!session.restores.complete(restoreReport.request_id, BridgeReply.Answered(restoreReport))) {
                    countLate()
                }
            backupResult != null ->
                if (!session.backups.complete(backupResult.request_id, BridgeReply.Answered(backupResult))) {
                    countLate()
                }
            firewallResult != null ->
                if (!session.firewalls.complete(firewallResult.request_id, BridgeReply.Answered(firewallResult))) {
                    countLate()
                }
            rawBatch != null -> onRawBatch(rawBatch)
            rawReadResult != null ->
                if (!session.rawReads.complete(rawReadResult.request_id, BridgeReply.Answered(rawReadResult))) {
                    countLate()
                }
            qmdlChunk != null -> onQmdlChunk(session, qmdlChunk)
            ringEvents != null -> onRingEvents(session, ringEvents)
            fileReadResult != null ->
                if (!session.fileReads.complete(fileReadResult.request_id, BridgeReply.Answered(fileReadResult))) {
                    countLate()
                }
            offlineDecodeResult != null -> onOfflineDecodeResult(session, offlineDecodeResult)
            // One counter makes every request ID, so an ExtAck belongs to at most one of the two.
            extAck != null ->
                if (!session.ringClears.complete(extAck.request_id, BridgeReply.Answered(extAck)) &&
                    !session.snapshotRecords.complete(extAck.request_id, BridgeReply.Answered(extAck))
                ) {
                    countLate()
                }
            snapshotStatus != null ->
                if (!session.snapshots.complete(snapshotStatus.request_id, BridgeReply.Answered(snapshotStatus))) {
                    countLate()
                }
            moduleResult != null ->
                if (!session.modules.complete(moduleResult.request_id, BridgeReply.Answered(moduleResult))) {
                    countLate()
                }
            systemResult != null ->
                if (!session.systemCommands.complete(systemResult.request_id, BridgeReply.Answered(systemResult))) {
                    countLate()
                }
            // Frames for the bridge, and frame types of a newer bridge.
            else -> countIgnored()
        }
    }

    /**
     * Collects the chunks of one modem log window. The answer is complete at the chunk with `last`
     * set or with an error status. Chunks of a request that no one waits for are dropped, and an
     * answer with more than [MAX_QMDL_CHUNKS] chunks ends as unknown.
     */
    private fun onQmdlChunk(session: Session, chunk: QmdlChunk) {
        val id = chunk.request_id
        if (!session.qmdls.isWaiting(id)) {
            countLate()
            return
        }
        val parts = session.qmdlParts.getOrPut(id) { ArrayList() }
        if (parts.size >= MAX_QMDL_CHUNKS) {
            session.qmdlParts.remove(id)
            session.qmdls.complete(id, BridgeReply.Unknown(BridgeReplyReasons.FRAME_TOO_LARGE))
            return
        }
        parts.add(chunk)
        if (chunk.last || chunk.status != ExtStatus.EXT_STATUS_OK) {
            session.qmdlParts.remove(id)
            if (!session.qmdls.complete(id, BridgeReply.Answered(parts.toList()))) countLate()
        }
    }

    /**
     * Hands one part of a ring replay to the request that waits for it. A part of a request that
     * no one waits for is dropped. The reader never waits here: the channel of a window is
     * unlimited, and the window size bounds it.
     */
    private fun onOfflineDecodeResult(session: Session, part: OfflineDecodeResult) {
        val channel = session.offlineDecodes[part.request_id]
        if (channel == null || !channel.trySend(part).isSuccess) countLate()
    }

    private fun onRingEvents(session: Session, part: RingEvents) {
        val channel = session.ringReplays[part.request_id]
        if (channel == null || !channel.trySend(part).isSuccess) countLate()
    }

    private fun onHelloReject(session: Session, reject: HelloReject) {
        val end = when (reject.reason) {
            HelloReject.Reason.REASON_API_LEVEL -> End(BridgeState.REFUSED, BridgeReasons.API_MISMATCH, null)
            HelloReject.Reason.REASON_SCHEMA -> End(BridgeState.REFUSED, BridgeReasons.SCHEMA_MISMATCH, null)
            HelloReject.Reason.REASON_BUSY -> End(BridgeState.DOWN, BridgeReasons.BUSY, null)
            HelloReject.Reason.REASON_UNSPECIFIED,
            HelloReject.Reason.REASON_INTERNAL,
            HelloReject.Reason.REASON_NOT_HELLO,
            -> End(BridgeState.DOWN, BridgeReasons.HELLO_REJECTED, null)
        }
        session.end(end)
    }

    private suspend fun onHelloAck(
        sessionScope: CoroutineScope,
        session: Session,
        config: BridgeSessionConfig,
        ack: HelloAck,
    ) {
        if (!IpcProtocol.acceptsApiLevel(IpcConstants.IPC_API_LEVEL, ack.min_api, ack.max_api)) {
            session.end(End(BridgeState.REFUSED, BridgeReasons.API_MISMATCH, GOODBYE_API_MISMATCH))
            return
        }
        if (ack.session_id == 0L || !isValidRing(ack.ring_first_seq, ack.ring_last_seq)) {
            session.end(End(BridgeState.DOWN, BridgeReasons.PROTOCOL_ERROR, GOODBYE_PROTOCOL))
            return
        }
        val stalled = ack.previous_session_end == HelloAck.SessionEnd.SESSION_END_CLIENT_STALLED
        statsState.update {
            it.copy(connections = it.connections + 1, clientStalls = it.clientStalls + if (stalled) 1 else 0)
        }
        if (!cursorLoaded) {
            // Once for each process: resume where the previous app process stopped.
            cursorLoaded = true
            cursorStore.load()?.let { cursor.restore(it) }
        }
        session.firstRingSeq = ack.ring_first_seq
        session.newestRingSeq = ack.ring_last_seq
        val plan = cursor.planResume(ack.ring_last_seq)
        saveCursor()
        session.phase = Phase.ACKED
        val setup = listOf(
            Frame(configure = configureFrame(config)),
            Frame(subscribe = subscribeFrame(config, plan.fromSeq)),
        )
        for (frame in setup) {
            val problem = session.enqueue(frame) ?: continue
            val state = if (problem == BridgeReplyReasons.FRAME_TOO_LARGE) BridgeState.REFUSED else BridgeState.DOWN
            session.end(End(state, SETUP_REASON_PREFIX + problem, null))
            return
        }
        if (plan.ringReset) {
            // The bridge started a new ring: events after the last acknowledged one are gone.
            statsState.update { it.copy(clientGapMarkers = it.clientGapMarkers + 1) }
            deliver(session, listOf(clientGapMarker(lastUpEndElapsedNs ?: 0L, MonitoringGap.Reason.REASON_BRIDGE_DOWN)))
        } else if (plan.historyUnknown) {
            // No resume point and the ring holds events that this client skips: nobody knows if
            // an app process received them. The start of that period is unknown (0).
            statsState.update { it.copy(clientGapMarkers = it.clientGapMarkers + 1) }
            deliver(session, listOf(clientGapMarker(0L, MonitoringGap.Reason.REASON_APP_KILLED)))
        }
        catchUpModemRestarts(session, ack, plan)
        session.upSinceNanos = monotonicNanos()
        session.phase = Phase.UP
        healthState.value = BridgeHealth(
            state = BridgeState.UP,
            bridgeVersion = ack.bridge_version.take(MAX_TEXT_CHARS),
            sessionId = ack.session_id,
            capabilities = ack.capabilities.take(MAX_CAPABILITIES).map { it.take(MAX_TEXT_CHARS) },
        )
    }

    /**
     * Hands on the modem restarts that came while the app did not see the stream. The stream
     * carries them itself when it resumes at the saved point, so the client makes events only
     * when it starts without a resume point or on a new ring: then the record of the bridge is
     * the only source. The ledger remembers what it made events for, so the real events of the
     * new ring do not count a second time.
     */
    private suspend fun catchUpModemRestarts(session: Session, ack: HelloAck, plan: EventCursor.ResumePlan) {
        val record = ack.modem_restarts
        if (record == null) {
            NjLog.i(ModemRestartCatchUpLog.TAG, ModemRestartCatchUpLog.NO_RECORD)
            return
        }
        if (!plan.ringReset && !plan.historyUnknown) {
            // The resume replays the events. Only the first record that this app sees is kept
            // as the baseline, so that history before it does not count as missed.
            restartLedger.baseline(record)
            NjLog.i(ModemRestartCatchUpLog.TAG, ModemRestartCatchUpLog.RESUME_CARRIES)
            return
        }
        val missed = restartLedger.catchUp(record)
        ModemRestartCatchUpLog.write(missed)
        if (missed.isEmpty()) return
        val firstSeq = maxOf(clientMarkerSeq + 1, wallMillis())
        val events = ModemRestartEvents.build(
            missed = missed,
            backend = CLIENT_BACKEND,
            schemaMinor = EVENT_SCHEMA_MINOR,
            nowElapsedNs = elapsedNanos(),
            nowWallMs = wallMillis(),
            firstSeq = firstSeq,
        )
        clientMarkerSeq = firstSeq + events.size - 1
        deliver(session, events)
    }

    private suspend fun onBatch(session: Session, batch: EventBatch) {
        batch.last_seq?.let { last -> session.newestRingSeq = maxOf(session.newestRingSeq ?: 0L, last) }
        val verdict = cursor.check(batch)
        if (verdict.problem != null) {
            publishCursorStats(batches = 1)
            session.end(End(BridgeState.DOWN, BridgeReasons.PROTOCOL_ERROR, GOODBYE_PROTOCOL))
            return
        }
        // Each modem state event passes the ledger before it goes on, so the restart count is
        // raised when the reconcile trigger of the event runs. A real event of a restart that
        // the client already made an event for is dropped.
        val handOn = verdict.events.filter { restartLedger.process(it) }
        if (handOn.isNotEmpty()) {
            val delivery = Delivery(handOn)
            try {
                deliver(session, delivery)
            } catch (e: CancellationException) {
                // A cancelled send can still have handed the batch on. Acknowledge it then, so
                // that the next connection does not deliver it twice.
                if (!delivery.undelivered) {
                    cursor.commit(verdict.ackTo)
                    saveCursor()
                }
                throw e
            }
        }
        cursor.commit(verdict.ackTo)
        if (verdict.ackTo != null) saveCursor()
        publishCursorStats(batches = 1)
    }

    /** Stores the resume point after each commit. A failed write is counted. */
    private fun saveCursor() {
        val next = cursor.nextSeq ?: return
        if (!cursorStore.save(next)) {
            statsState.update { it.copy(cursorSaveFailures = it.cursorSaveFailures + 1) }
        }
    }

    private fun onHealth(session: Session, health: Health) {
        if (session.phase != Phase.UP) {
            countIgnored()
            return
        }
        healthState.update { if (it.state == BridgeState.UP) it.copy(status = health) else it }
    }

    /**
     * Joins the parts of a chunked answer. Parts must come in index order, from 0, with none
     * missing or repeated. The answer is whole at the part with `last` set, when the joined size
     * and the SHA-256 match that part. Any other case gives one `chunk_invalid` error for the ID.
     */
    private fun onCommandChunk(session: Session, result: CommandResult, chunk: PayloadChunk) {
        val id = result.id
        if (!session.commands.isWaiting(id)) {
            session.commandParts.remove(id)
            countLate()
            return
        }
        val assembly = session.commandParts.getOrPut(id) { ChunkAssembly() }
        val joinedSize = assembly.bytes + result.payload.size
        if (chunk.index != assembly.parts.size || assembly.parts.size >= MAX_CHUNK_PARTS ||
            joinedSize > MAX_JOINED_PAYLOAD_BYTES
        ) {
            failChunks(session, id)
            return
        }
        assembly.parts.add(result.payload)
        assembly.bytes = joinedSize
        if (!chunk.last) return
        session.commandParts.remove(id)
        val joined = Buffer().also { buffer -> assembly.parts.forEach { buffer.write(it) } }.readByteString()
        if (chunk.total_bytes != joined.size.toLong() || chunk.sha256 != joined.sha256()) {
            failChunks(session, id)
            return
        }
        if (!session.commands.complete(id, BridgeReply.Answered(result.copy(payload = joined, chunk = null)))) countLate()
    }

    private fun failChunks(session: Session, id: Long) {
        session.commandParts.remove(id)
        val error = CommandResult(id = id, status = CommandResult.Status.STATUS_ERROR, error_code = CHUNK_INVALID)
        if (!session.commands.complete(id, BridgeReply.Answered(error))) countLate()
    }

    private fun onCommandResult(session: Session, result: CommandResult) {
        val chunk = result.chunk
        if (result.id != 0L && chunk != null) {
            onCommandChunk(session, result, chunk)
            return
        }
        if (result.id != 0L) {
            if (!session.commands.complete(result.id, BridgeReply.Answered(result))) countLate()
            return
        }
        // Id 0 answers no command. The bridge uses it for notices about frames of the client.
        when (result.status) {
            CommandResult.Status.STATUS_UNSUPPORTED ->
                statsState.update { it.copy(unsupportedNotices = it.unsupportedNotices + 1) }
            // The bridge refused Configure. The session cannot load the profile again, so the
            // client ends it and tries again later. Only the Configure refusal codes count: other
            // id 0 answers (for example "invalid_id") are not about Configure.
            CommandResult.Status.STATUS_REFUSED,
            CommandResult.Status.STATUS_ERROR,
            -> {
                val code = sanitizeCode(result.error_code)
                if (isConfigureRefusal(code)) {
                    session.end(End(BridgeState.REFUSED, code, GOODBYE_CONFIGURE_REFUSED))
                } else {
                    countIgnored()
                }
            }
            CommandResult.Status.STATUS_UNSPECIFIED,
            CommandResult.Status.STATUS_OK,
            CommandResult.Status.STATUS_TIMEOUT,
            -> countIgnored()
        }
    }

    /** Ends the connection when the bridge does not answer `Hello` within the handshake time limit. */
    private suspend fun handshakeTimer(session: Session) {
        delay(timings.handshakeTimeoutMs)
        if (session.phase == Phase.HELLO && !session.ended.isCompleted) {
            session.end(End(BridgeState.DOWN, BridgeReasons.HANDSHAKE_TIMEOUT, null))
        }
    }

    private suspend fun deliver(session: Session, events: List<NormalizedEvent>) {
        deliver(session, Delivery(events))
    }

    private suspend fun deliver(session: Session, delivery: Delivery) {
        // The queue drops its oldest batch when it is full, so this send never waits.
        batches.send(delivery)
        statsState.update { it.copy(eventsDelivered = it.eventsDelivered + delivery.events.size) }
    }

    /** Counts the events of a batch that the queue dropped for a newer one, or that it never handed on. */
    private fun dropped(delivery: Delivery) {
        delivery.undelivered = true
        val count = delivery.events.size.toLong()
        statsState.update { it.copy(droppedByClient = it.droppedByClient + count) }
    }

    private fun publishCursorStats(batches: Long) {
        statsState.update {
            it.copy(
                batchesReceived = it.batchesReceived + batches,
                duplicateBatches = cursor.duplicateBatches,
                overlappingBatches = cursor.overlappingBatches,
                gapMarkers = cursor.gapMarkers,
                unexplainedSkippedSeqs = cursor.unexplainedSkippedSeqs,
                droppedByBridge = cursor.droppedByBridge,
            )
        }
    }

    /**
     * Hands a raw research batch on without waiting. A batch of a stream that the client did not
     * ask for, or with more records than one frame can sensibly hold, is counted as ignored.
     */
    private fun onRawBatch(batch: RawBatch) {
        if (batch.stream !in RESEARCH_STREAMS || batch.records.size > MAX_RAW_RECORDS) {
            countIgnored()
            return
        }
        rawState.tryEmit(batch)
    }

    private fun countIgnored() {
        statsState.update { it.copy(ignoredFrames = it.ignoredFrames + 1) }
    }

    private fun countLate() {
        statsState.update { it.copy(lateReplies = it.lateReplies + 1) }
    }

    private fun helloFrame(config: BridgeSessionConfig): Frame {
        val nonce = ByteArray(NONCE_BYTES)
        random.nextBytes(nonce)
        return Frame(
            hello = Hello(
                api_level = IpcConstants.IPC_API_LEVEL,
                schema_minor = EVENT_SCHEMA_MINOR,
                app_version = config.appVersion.take(MAX_TEXT_CHARS),
                identifier_salt = config.identifierSalt.toByteString(),
                session_nonce = nonce.toByteString(),
            ),
        )
    }

    private fun configureFrame(config: BridgeSessionConfig): Configure = Configure(
        profile_bytes = config.profileBytes.toByteString(),
        qdb_sha256 = config.qdbSha256.toByteString(),
        app_uid = config.appUid,
        cert_pin = config.certPin.toByteString(),
        qdbs = config.qdbs,
    )

    /**
     * The `Subscribe` of a session: events, health and the raw research streams.
     *
     * The raw streams are research only: the bridge sends them only while the research mode that
     * the app pushes (`KIND_RESEARCH_MODE`) is on, so asking for them in every session costs
     * nothing outside research mode. The session never has to reconnect when research mode
     * changes.
     */
    private fun subscribeFrame(config: BridgeSessionConfig, fromSeq: Long): Subscribe = Subscribe(
        streams = listOf(StreamKind.STREAM_KIND_EVENTS, StreamKind.STREAM_KIND_HEALTH) + RESEARCH_STREAMS,
        mask_set = config.maskSet,
        custom_mask = config.customMask.toByteString(),
        from_seq = fromSeq,
    )

    /**
     * A `MonitoringGap` that the client makes.
     *
     * The event store removes duplicates by (backend, seq). So the sequence number must not
     * repeat across app processes: it starts from the wall clock in milliseconds and then
     * increases by at least 1 for each marker.
     *
     * @param startElapsedNs Start of the gap. 0 means unknown.
     */
    private fun clientGapMarker(startElapsedNs: Long, reason: MonitoringGap.Reason): NormalizedEvent {
        val now = elapsedNanos()
        clientMarkerSeq = maxOf(clientMarkerSeq + 1, wallMillis())
        return NormalizedEvent(
            seq = clientMarkerSeq,
            ts_elapsed_ns = now,
            sim = -1,
            source = Source.SOURCE_APP,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = CLIENT_BACKEND,
            ts_wall_ms = wallMillis(),
            schema_minor = EVENT_SCHEMA_MINOR,
            monitoring_gap = MonitoringGap(
                start_elapsed_ns = startElapsedNs,
                end_elapsed_ns = now,
                reason = reason,
            ),
        )
    }

    /** Phases of one connection, in order. */
    private enum class Phase {
        /** `Hello` sent. Waiting for `HelloAck`. */
        HELLO,

        /** `HelloAck` received. The set-up frames are going out. */
        ACKED,

        /** Set-up sent. Events arrive and requests can go out. */
        UP,
    }

    /**
     * How a connection ends.
     *
     * @property goodbye Reason for a `Goodbye` to the bridge, or null to close without one.
     */
    private data class End(val state: BridgeState, val reason: String, val goodbye: String?)

    private data class SessionOutcome(val state: BridgeState, val reason: String, val upForMs: Long?)

    /** The parts of one chunked answer so far. */
    private class ChunkAssembly {
        val parts = ArrayList<ByteString>()
        var bytes = 0L
    }

    /** One batch for the event queue. [undelivered] is set when the queue did not take it. */
    private class Delivery(val events: List<NormalizedEvent>) {
        @Volatile
        var undelivered: Boolean = false
    }

    /** State of one connection. */
    private inner class Session(val connection: BridgeConnection) {
        val outbound = Channel<ByteArray>(OUTBOUND_FRAMES)
        val commands = PendingReplies<BridgeReply<CommandResult>>(MAX_PENDING_COMMANDS)

        /** The parts so far of each waiting chunked answer. Only the reader adds to it. */
        val commandParts = ConcurrentHashMap<Long, ChunkAssembly>()
        val writes = PendingReplies<BridgeReply<WriteResult>>(MAX_PENDING_WRITES)
        val restores = PendingReplies<BridgeReply<RestoreReport>>(MAX_PENDING_RESTORES)
        val backups = PendingReplies<BridgeReply<BackupResult>>(MAX_PENDING_BACKUPS)
        val firewalls = PendingReplies<BridgeReply<FirewallResult>>(MAX_PENDING_FIREWALL)
        val rawReads = PendingReplies<BridgeReply<RawFrameReadResult>>(MAX_PENDING_RAW_READS)
        val qmdls = PendingReplies<BridgeReply<List<QmdlChunk>>>(MAX_PENDING_QMDL)
        val modules = PendingReplies<BridgeReply<ModuleResult>>(MAX_PENDING_MODULE)
        val systemCommands = PendingReplies<BridgeReply<SystemCommandResult>>(MAX_PENDING_SYSTEM)
        val ringClears = PendingReplies<BridgeReply<ExtAck>>(MAX_PENDING_RING_CLEAR)
        val snapshots = PendingReplies<BridgeReply<SnapshotStatus>>(MAX_PENDING_SNAPSHOT)
        val snapshotRecords = PendingReplies<BridgeReply<ExtAck>>(MAX_PENDING_SNAPSHOT_RECORD)
        val fileReads = PendingReplies<BridgeReply<FileReadResult>>(MAX_PENDING_FILE_READS)

        /** The part channel of each waiting offline decode. Only the reader sends to it. */
        val offlineDecodes = ConcurrentHashMap<Long, Channel<OfflineDecodeResult>>()

        /** The part channel of each waiting ring replay window. Only the reader sends to it. */
        val ringReplays = ConcurrentHashMap<Long, Channel<RingEvents>>()
        val activeReplays = java.util.concurrent.atomic.AtomicInteger()

        /** The oldest ring sequence at `HelloAck`, or null when the ring was empty. */
        @Volatile
        var firstRingSeq: Long? = null

        /** The newest ring sequence that this session knows: `HelloAck`, then each batch. */
        @Volatile
        var newestRingSeq: Long? = null

        /** The chunks so far of each waiting modem log window. Only the reader adds to it. */
        val qmdlParts = ConcurrentHashMap<Long, MutableList<QmdlChunk>>()
        val ended = CompletableDeferred<End>()

        @Volatile
        var phase: Phase = Phase.HELLO

        @Volatile
        var upSinceNanos: Long? = null

        /** Ends the connection. The first call wins. */
        fun end(end: End) {
            ended.complete(end)
        }

        /**
         * Queues one frame for the writer.
         *
         * @return null when queued, else one of [BridgeReplyReasons].
         */
        fun enqueue(frame: Frame): String? {
            val bytes = Frame.ADAPTER.encode(frame)
            if (bytes.size > IpcConstants.MAX_FRAME_BYTES) return BridgeReplyReasons.FRAME_TOO_LARGE
            val result = outbound.trySend(bytes)
            return when {
                result.isSuccess -> null
                result.isClosed -> BridgeReplyReasons.NOT_CONNECTED
                else -> BridgeReplyReasons.QUEUE_FULL
            }
        }

        /**
         * Queues a frame and waits while the queue is full, so a long upload (an imported file)
         * goes at the speed of the socket. Never waits when the session is closed.
         *
         * @return null when queued, else one of [BridgeReplyReasons].
         */
        suspend fun enqueueWait(frame: Frame): String? {
            val bytes = Frame.ADAPTER.encode(frame)
            if (bytes.size > IpcConstants.MAX_FRAME_BYTES) return BridgeReplyReasons.FRAME_TOO_LARGE
            return try {
                outbound.send(bytes)
                null
            } catch (_: kotlinx.coroutines.channels.ClosedSendChannelException) {
                BridgeReplyReasons.NOT_CONNECTED
            }
        }

        /** Queues a frame whose loss is counted but does no other harm. */
        fun sendBestEffort(frame: Frame) {
            if (enqueue(frame) != null) {
                statsState.update { it.copy(outboundDrops = it.outboundDrops + 1) }
            }
        }

        /** Closes the connection. Every waiting request gets [BridgeReply.Unknown]. */
        fun close() {
            outbound.close()
            val lost = BridgeReply.Unknown(BridgeReplyReasons.CONNECTION_LOST)
            commands.closeAll(lost)
            writes.closeAll(lost)
            restores.closeAll(lost)
            backups.closeAll(lost)
            firewalls.closeAll(lost)
            rawReads.closeAll(lost)
            qmdls.closeAll(lost)
            modules.closeAll(lost)
            systemCommands.closeAll(lost)
            ringClears.closeAll(lost)
            snapshots.closeAll(lost)
            snapshotRecords.closeAll(lost)
            fileReads.closeAll(lost)
            offlineDecodes.values.forEach { it.close() }
            // A waiting replay sees its channel end and answers as lost.
            ringReplays.values.forEach { it.close() }
            qmdlParts.clear()
            commandParts.clear()
            connection.close()
        }
    }

    internal companion object {
        /** The command kinds that the bridge answers one at a time on its read lane. */
        private val SERIAL_READ_KINDS: Set<Command.Kind> = setOf(
            Command.Kind.KIND_VERNO,
            Command.Kind.KIND_EXT_BUILD_ID,
            Command.Kind.KIND_EFS_READ,
            Command.Kind.KIND_EFS_STAT,
            Command.Kind.KIND_EFS_LIST,
            Command.Kind.KIND_QMI_REQUEST,
        )

        /** Minor version of the event schema that this client knows. */
        const val EVENT_SCHEMA_MINOR: Int = 0

        /** Backend name of the markers that the client makes. */
        const val CLIENT_BACKEND: String = "app"

        /**
         * Event batches that wait for the collector. A full queue drops its oldest batch, so the
         * reader never waits and a slow collector never delays a reply.
         */
        const val EVENT_QUEUE_BATCHES = 64

        /** The most bytes of frame data that the bridge puts in one `RawFrameReadResult`. */
        const val RAW_READ_BYTE_BUDGET = 786_432

        /** A command payload above this size goes out in parts. */
        const val CHUNK_THRESHOLD_BYTES = 786_432

        /** The size of each part of a chunked payload, except the last. */
        const val CHUNK_PART_BYTES = 524_288

        /** The largest payload, sent or received, after the parts are joined: 16 MiB. */
        const val MAX_JOINED_PAYLOAD_BYTES = 16L * 1024L * 1024L

        /** The most parts of one chunked answer. */
        const val MAX_CHUNK_PARTS = 1_024

        /** Error code of a chunked answer that did not join correctly. */
        const val CHUNK_INVALID = "chunk_invalid"

        /** Raw research batches kept for a slow collector before the oldest is dropped. */
        const val RAW_QUEUE_BATCHES = 64

        /** Unsolicited restore reports kept for a slow collector. */
        const val UNSOLICITED_RESTORE_BUFFER = 8

        /** The most records in one raw batch. A larger batch is ignored. */
        const val MAX_RAW_RECORDS = 4_096

        /**
         * The raw research streams that the console shows: debug strings, encrypted-log metadata
         * and structured indications. Raw log frames are left out: they are the largest stream
         * and the console has no view for them.
         */
        val RESEARCH_STREAMS: List<StreamKind> = listOf(
            StreamKind.STREAM_KIND_RAW_F3,
            StreamKind.STREAM_KIND_RAW_META,
            StreamKind.STREAM_KIND_QMI_INDICATIONS,
        )
        const val OUTBOUND_FRAMES = 128
        const val MAX_PENDING_COMMANDS = 64
        const val MAX_PENDING_WRITES = 16
        const val MAX_PENDING_RESTORES = 4
        const val MAX_PENDING_FIREWALL = 4
        const val DEFAULT_WRITE_TIMEOUT_MS = 10_000L
        const val DEFAULT_RESTORE_TIMEOUT_MS = 30_000L

        /** The bridge runs one backup at a time; a second one gets a busy answer. */
        const val MAX_PENDING_BACKUPS = 2

        /** The bridge stops waiting for a backup after 120 s. The client waits a little longer. */
        const val DEFAULT_BACKUP_TIMEOUT_MS = 150_000L
        /** A replace of 128 uids runs up to about 1,000 short iptables commands. */
        const val DEFAULT_FIREWALL_TIMEOUT_MS = 60_000L

        /** A raw frame read is one lookup per reference in the bridge memory ring. */
        const val MAX_PENDING_RAW_READS = 8
        const val DEFAULT_RAW_READ_TIMEOUT_MS = 10_000L

        /** A modem log window is up to 64 MiB, in chunks of 256 KiB. */
        const val MAX_PENDING_QMDL = 2
        const val DEFAULT_QMDL_TIMEOUT_MS = 60_000L
        const val MAX_QMDL_CHUNKS = 300

        /** A ring replay asks for this many sequence numbers at a time. */
        const val RING_WINDOW_SEQS = 256L
        const val MAX_PENDING_RING_REPLAY = 2

        /** The default longest wait for the next part of a window. */
        const val RING_WINDOW_WAIT_MS = 20_000L
        const val MAX_PENDING_RING_CLEAR = 2
        const val MAX_PENDING_FILE_READS = 4
        const val DEFAULT_FILE_READ_TIMEOUT_MS = 10_000L

        /** One offline decode at a time: the bridge decodes one imported file per session. */
        const val MAX_PENDING_OFFLINE_DECODE = 1

        /** The longest wait for the bridge between two parts of an offline decode. */
        const val OFFLINE_DECODE_WAIT_MS = 30_000L

        /** The most bytes of an imported file in one request frame. */
        const val OFFLINE_DECODE_CHUNK_BYTES = 65_536
        const val DEFAULT_RING_CLEAR_TIMEOUT_MS = 10_000L

        /**
         * Stock snapshot: one begin per scope (global and each SIM) can wait at once. The bridge
         * holds a run for at most 60 s, so the default wait is a little longer. A record or a status
         * read is one short exchange. A record has one wait per change in flight.
         */
        const val MAX_PENDING_SNAPSHOT = 4
        const val MAX_PENDING_SNAPSHOT_RECORD = 8
        const val DEFAULT_SNAPSHOT_TIMEOUT_MS = 65_000L
        const val DEFAULT_SNAPSHOT_RECORD_TIMEOUT_MS = 10_000L

        /** The message version of every snapshot message that this client sends. */
        const val SNAPSHOT_VERSION = 1

        /** Module requests: overlay writes and module actions, a few at a time. */
        const val MAX_PENDING_MODULE = 8
        const val DEFAULT_MODULE_TIMEOUT_MS = 15_000L

        /** System commands: a few at a time. The bridge runs each as one short program. */
        const val MAX_PENDING_SYSTEM = 8
        const val DEFAULT_SYSTEM_TIMEOUT_MS = 15_000L

        /** The message version of every `SystemCommand` that this client sends. */
        const val SYSTEM_COMMAND_VERSION = 1

        /** Longest time limit of one request: 10 min. It also fits the uint32 field. */
        const val MAX_TIMEOUT_MS = 600_000L
        const val STOP_GRACE_MS = 1_000L
        const val GOODBYE_FLUSH_MS = 500L
        const val NONCE_BYTES = 16
        const val MAX_TEXT_CHARS = 64
        const val MAX_CAPABILITIES = 64
        const val MAX_CODE_CHARS = 48
        const val NANOS_PER_MS = 1_000_000L
        const val SETUP_REASON_PREFIX = "setup_"

        const val GOODBYE_SHUTDOWN = "shutdown"
        const val GOODBYE_MALFORMED = "malformed_frame"
        const val GOODBYE_FRAME_TOO_LARGE = "frame_too_large"
        const val GOODBYE_OUT_OF_ORDER = "setup_out_of_order"
        const val GOODBYE_PROTOCOL = "protocol_error"
        const val GOODBYE_API_MISMATCH = "api_mismatch"
        const val GOODBYE_CONFIGURE_REFUSED = "configure_refused"

        /**
         * Makes a code from the bridge safe for state and logs: lower-case letters, digits and
         * '_' only, at most [MAX_CODE_CHARS] characters. An empty result gives "unspecified".
         */
        fun sanitizeCode(raw: String): String {
            val code = buildString {
                for (ch in raw) {
                    if (length >= MAX_CODE_CHARS) break
                    val lower = ch.lowercaseChar()
                    if (lower in 'a'..'z' || lower in '0'..'9' || lower == '_') append(lower)
                }
            }
            return code.ifEmpty { "unspecified" }
        }

        /** Error codes of the bridge for a refused Configure, as exact codes or prefixes. */
        private val CONFIGURE_REFUSAL_CODES = setOf(
            "app_uid_invalid",
            "configure_busy",
        )
        private val CONFIGURE_REFUSAL_PREFIXES = listOf("profile_", "cert_pin_", "qdb_")

        /** True when an id 0 refusal or error is the answer to Configure. */
        fun isConfigureRefusal(code: String): Boolean =
            code in CONFIGURE_REFUSAL_CODES || CONFIGURE_REFUSAL_PREFIXES.any { code.startsWith(it) }

        /** The ring range in `HelloAck`: both values or none, not negative, first before last. */
        fun isValidRing(first: Long?, last: Long?): Boolean = when {
            first == null && last == null -> true
            first == null || last == null -> false
            else -> first >= 0L && last >= first && last < Long.MAX_VALUE
        }
    }
}
