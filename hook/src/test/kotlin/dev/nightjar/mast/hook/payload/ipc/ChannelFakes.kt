package dev.nightjar.mast.hook.payload.ipc

import dev.nightjar.mast.hook.core.HookReport
import dev.nightjar.mast.hook.core.HookReporter
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A scheduler that runs nothing until the test asks. It has no timed tasks: the interface cannot
 * schedule one. [advance] stands for time that passes, and it runs the queued tasks only.
 */
internal class ManualScheduler : ChannelScheduler {
    private val queue = ArrayDeque<() -> Unit>()
    var stopped = false

    override fun execute(task: () -> Unit): Boolean {
        if (stopped) return false
        queue.addLast(task)
        return true
    }

    /** Runs queued tasks, also the ones they queue, until none is left. */
    fun runPending() {
        var steps = 0
        while (queue.isNotEmpty()) {
            check(steps++ < MAX_STEPS) { "The channel queues tasks without end" }
            queue.removeFirst().invoke()
        }
    }

    /** Runs only the oldest queued task. Returns false when nothing was queued. */
    fun runOne(): Boolean {
        val task = queue.removeFirstOrNull() ?: return false
        task()
        return true
    }

    /** Time passes. Nothing is scheduled, so only the queued tasks run. */
    @Suppress("UNUSED_PARAMETER")
    fun advance(ms: Long) = runPending()

    private companion object {
        const val MAX_STEPS = 100_000
    }
}

internal class FakeSinkEndpoint(var registerAnswer: Int? = HookIpc.PROTOCOL_VERSION) : SinkEndpoint {
    var linkResult = true
    var deathCallback: (() -> Unit)? = null
    var unlinkCount = 0
    var successfulEventsBeforeFailure = Int.MAX_VALUE
    var manifestResult = true
    var dropResult = true
    val registrations = mutableListOf<Pair<String, List<String>>>()
    val manifests = mutableListOf<List<String>>()
    val events = mutableListOf<Pair<Long, ByteArray>>()
    val dropReports = mutableListOf<Long>()

    override fun linkToDeath(onDeath: () -> Unit): Boolean {
        if (!linkResult) return false
        deathCallback = onDeath
        return true
    }

    /** What [isAlive] answers. A test sets it false before the death is processed. */
    @Volatile
    var alive: Boolean = true

    override fun isAlive(): Boolean = alive

    override fun unlinkToDeath() {
        unlinkCount++
        deathCallback = null
    }

    override fun register(processName: String, hookIds: List<String>): Int? {
        registrations += processName to hookIds
        return registerAnswer
    }

    override fun onManifestChanged(hookIds: List<String>): Boolean {
        if (manifestResult) manifests += hookIds
        return manifestResult
    }

    override fun onEvent(channelSeq: Long, normalizedEvent: ByteArray): Boolean {
        if (events.size >= successfulEventsBeforeFailure) return false
        events += channelSeq to normalizedEvent
        return true
    }

    override fun onEventsDropped(droppedTotal: Long): Boolean {
        if (dropResult) dropReports += droppedTotal
        return dropResult
    }

    var confirmResult = true
    val confirmRequests = mutableListOf<Triple<Long, Int, ByteArray>>()

    override fun onConfirmRequest(confirmId: Long, kind: Int, details: ByteArray): Boolean {
        if (confirmResult) confirmRequests += Triple(confirmId, kind, details)
        return confirmResult
    }

    fun die() {
        deathCallback?.invoke()
    }

    /** The NormalizedEvent seq values of the received events, in order. */
    fun eventSeqs(): List<Long> = events.map { NormalizedEvent.ADAPTER.decode(it.second).seq }

    fun channelSeqs(): List<Long> = events.map { it.first }
}

internal class FakeSinkBinder : SinkBinder {
    var bindResult = true
    var binds = 0
    var unbinds = 0

    /** What [waitsForContext] answers. */
    override var waitsForContext: Boolean = false

    private var availableListener: (() -> Unit)? = null

    override fun onAvailable(listener: () -> Unit) {
        availableListener = listener
    }

    /** An availability event: the user unlocked, the app announced itself or the system server granted the sink. */
    fun announce() = checkNotNull(availableListener) { "The channel did not register for events" }.invoke()

    private var connected: ((SinkEndpoint) -> Unit)? = null
    private var disconnected: (() -> Unit)? = null
    private var suspended: (() -> Unit)? = null

    override fun bind(
        onConnected: (SinkEndpoint) -> Unit,
        onSuspended: () -> Unit,
        onDisconnected: () -> Unit,
    ): Boolean {
        binds++
        if (!bindResult) return false
        connected = onConnected
        suspended = onSuspended
        disconnected = onDisconnected
        return true
    }

    override fun unbind() {
        unbinds++
    }

    /** The connect callback of the latest bind. Tests keep it to deliver a late callback. */
    fun connectCallback(): (SinkEndpoint) -> Unit = checkNotNull(connected) { "No bind started" }

    fun connect(endpoint: SinkEndpoint) = connectCallback().invoke(endpoint)

    fun disconnect() = checkNotNull(disconnected) { "No bind started" }.invoke()

    /** The system's onServiceDisconnected: the bind stays and the system connects again. */
    fun suspend() = checkNotNull(suspended) { "No bind started" }.invoke()
}

/** Runs calls at once on the test thread. [timeout] makes every call fail like a timed-out call. */
internal class ImmediateCalls : CallRunner {
    var timeout = false
    var count = 0

    override fun <T : Any> call(timeoutMs: Long, call: () -> T): T? {
        count++
        if (timeout) return null
        return try {
            call()
        } catch (_: Throwable) {
            null
        }
    }
}

internal class RecordingReporter : HookReporter {
    val reports = CopyOnWriteArrayList<HookReport>()

    override fun report(report: HookReport) {
        reports += report
    }
}

internal fun hookEvent(
    seq: Long = 1,
    source: Source = Source.SOURCE_FW,
    backend: String = "hook",
): NormalizedEvent = NormalizedEvent(seq = seq, source = source, backend = backend)
