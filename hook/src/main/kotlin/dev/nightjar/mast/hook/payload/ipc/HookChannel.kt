package dev.nightjar.mast.hook.payload.ipc

import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookReport
import dev.nightjar.mast.hook.core.HookReporter
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The hook process's connection to the app.
 *
 * The first [attach] (a plug-in installs) or [send] starts a bind to the app's sink service. When
 * the bind connects, the channel checks that the installed app is signed like the module, links to
 * the app's death, and calls register() with this process's control endpoint, the process name and
 * the ids of the installed plug-ins. Only then does it send events.
 *
 * Events wait in a buffer of at most [capacity] events and [maxBufferBytes] encoded bytes while
 * the app is not connected. When it is full, the oldest events go and are counted. After a
 * reconnect the channel sends the drop total first, then the buffered events in order. Each event
 * is one one-way binder call. One flush run sends at most [HookIpc.MAX_EVENTS_PER_FLUSH] events
 * and stops after [HookIpc.MAX_BYTES_PER_FLUSH] bytes.
 *
 * The channel has no timer, no retry loop and no backoff. It binds only on an event:
 * - the first [attach] or [send] (the plug-in installs);
 * - an availability event from the binder ([SinkBinder.onAvailable]): the user unlocked, the app
 *   announced a start, or the system server granted the app's sink.
 * When the bind fails, the app refuses, the app dies, or a connect step fails, the channel unbinds
 * and waits in [State.WAITING] for the next availability event. Binder death ends the link at
 * once, and the next announce of the app links it again. An unexpected error during a connect step
 * ends the bind the same way. An availability event while a bind is still open means the app
 * started again, so the old bind ends and one new bind starts.
 *
 * Fail-open: each time the channel loses the app, and before each register(), it calls
 * [onDisconnected]. The caller ends the confirm session there, so every held operation passes through (fail-open
 * telephony). This covers unbind, a refusal, a failed call and binder death: each one ends in the same lose step.
 *
 * After each successful register() the channel calls [onConnected] with the endpoint, and counts
 * the session in [connections]. The caller opens the confirm session there. A new session starts
 * only after the channel told the caller that the previous one ended.
 *
 * Threads: [attach] and [send] may run on any thread, never block and never throw. Every other
 * step runs on the [scheduler] thread. The only blocking binder call, register(), runs through
 * [calls] with a time limit.
 */
internal class HookChannel(
    private val processName: String,
    private val binder: SinkBinder,
    private val isPeerTrusted: () -> Boolean,
    private val scheduler: ChannelScheduler,
    private val calls: CallRunner,
    private val reporter: HookReporter,
    private val onDisconnected: () -> Unit,
    private val onConnected: (SinkEndpoint) -> Unit = {},
    /**
     * Called on the scheduler thread when the buffer is empty again after events were dropped
     * since the last call. The channel has room again, so an owner can send what it lost.
     */
    private val onDrained: () -> Unit = {},
    capacity: Int = HookIpc.EVENT_BUFFER_CAPACITY,
    maxBufferBytes: Long = HookIpc.MAX_BUFFER_BYTES,
) {
    enum class State {
        /** Nothing has asked for the channel yet. */
        IDLE,

        /** A bind is in progress, or the channel is registering. */
        BINDING,

        /** Registered. Events flow to the app. */
        CONNECTED,

        /** No link. The channel waits for an availability event. Nothing is scheduled. */
        WAITING,
    }

    private val buffer = EventBuffer(capacity, maxBufferBytes)
    private val started = AtomicBoolean(false)
    private val flushQueued = AtomicBoolean(false)
    private val nextDropReport = AtomicLong(1)

    init {
        try {
            binder.onAvailable { scheduler.execute { onAppAvailable() } }
        } catch (_: Throwable) {
            // Without events the channel still binds on plug-in activity.
        }
    }

    private val hookIdsLock = Any()
    private val hookIds = LinkedHashSet<String>()
    private var manifestVersion = 0L

    // The fields below change only on the scheduler thread.
    @Volatile
    var state: State = State.IDLE
        private set
    private var generation = 0L
    private var endpoint: SinkEndpoint? = null
    private val pokeQueued = AtomicBoolean(false)
    private var sentManifestVersion = -1L
    private var reportedDrops = 0L
    private var drainedAtDrops = 0L

    /** Events dropped since the process started. */
    val droppedTotal: Long get() = buffer.droppedTotal

    /** Events that wait for the app. */
    val pendingCount: Int get() = buffer.size

    /** Successful register() calls since the process started. Each new value is a new app session. */
    @Volatile
    var connections: Long = 0L
        private set

    /**
     * Adds a plug-in to this process's manifest and starts the channel. Returns false when the id
     * is not a valid hook id or the manifest is full. Never throws.
     */
    fun attach(hookId: String): Boolean = guard(false) {
        if (!HookPlugin.ID_PATTERN.matches(hookId)) return@guard false
        synchronized(hookIdsLock) {
            if (hookId !in hookIds) {
                if (hookIds.size >= HookIpc.MAX_HOOK_IDS) return@guard false
                hookIds.add(hookId)
                manifestVersion++
            }
        }
        ensureStarted()
        // A connected channel sends the changed manifest in its next flush.
        queueFlush()
        true
    }

    /**
     * Queues one event for the app. Checks the source and backend, encodes the event and adds it to
     * the buffer. Never blocks and never throws. Encoding is more than a field copy, so a hook calls
     * this from its background thread, not from the hooked thread.
     */
    fun send(event: NormalizedEvent): SendResult = guard(SendResult.FAILED) {
        HookEventRules.refusal(event)?.let { return@guard it }
        val bytes = NormalizedEvent.ADAPTER.encode(event)
        if (bytes.size > HookIpc.MAX_EVENT_BYTES) return@guard SendResult.REJECTED_TOO_LARGE
        val kept = buffer.offer(bytes)
        if (!kept) reportDrops()
        ensureStarted()
        queueFlush()
        if (kept) SendResult.QUEUED else SendResult.QUEUED_DROPPED_OLDEST
    }

    private fun ensureStarted() {
        if (started.compareAndSet(false, true)) {
            if (!scheduler.execute { connect() }) started.set(false)
            return
        }
        // A process with no context yet has no event to wait for: plug-in activity is the event.
        if (state == State.WAITING && binder.waitsForContext && pokeQueued.compareAndSet(false, true)) {
            val queued = scheduler.execute {
                pokeQueued.set(false)
                if (state == State.WAITING) connect()
            }
            if (!queued) pokeQueued.set(false)
        }
    }

    /** The app may be reachable now (see [SinkBinder.onAvailable]). Runs on the channel thread. */
    private fun onAppAvailable(): Unit = guardOrLose {
        when (state) {
            State.CONNECTED -> {
                // An announce or a grant can come before the death of the old app is processed. A
                // sink that no longer answers is the old app: link to the new one now.
                if (endpoint?.isAlive() == false) {
                    lose()
                    connect()
                }
            }
            State.BINDING -> {
                // The app started again: the open bind belongs to the old one.
                lose()
                connect()
            }
            State.IDLE, State.WAITING -> {
                // An event before the first plug-in has nothing to link for.
                if (started.get()) connect()
            }
        }
    }

    private fun queueFlush() {
        if (flushQueued.compareAndSet(false, true) && !scheduler.execute { flush() }) {
            flushQueued.set(false)
        }
    }

    private fun connect(): Unit = guardOrLose {
        if (state != State.IDLE && state != State.WAITING) return@guardOrLose
        val bindGeneration = ++generation
        state = State.BINDING
        val bindStarted = try {
            binder.bind(
                onConnected = { connected -> scheduler.execute { onConnected(bindGeneration, connected) } },
                onSuspended = { scheduler.execute { onSuspended(bindGeneration) } },
                onDisconnected = { scheduler.execute { onLost(bindGeneration) } },
            )
        } catch (_: Throwable) {
            false
        }
        // A bind that could not start waits for an availability event.
        if (!bindStarted) lose()
    }

    private fun onConnected(bindGeneration: Long, connected: SinkEndpoint): Unit = guardOrLose {
        if (bindGeneration != generation || state != State.BINDING) return@guardOrLose
        val trusted = try {
            isPeerTrusted()
        } catch (_: Throwable) {
            false
        }
        if (!trusted) {
            // The installed app is not signed like the module: no event may reach it.
            lose()
            return@guardOrLose
        }
        if (!connected.linkToDeath { scheduler.execute { onSuspended(bindGeneration) } }) {
            lose()
            return@guardOrLose
        }
        // Kept from here on so that lose() removes the death link. Events flow only in CONNECTED.
        endpoint = connected
        // A new app session starts clean.
        notifyDisconnected()
        val (version, ids) = manifest()
        val answer = calls.call(HookIpc.REGISTER_TIMEOUT_MS) {
            connected.register(processName, ids) ?: CALL_FAILED
        }
        if (answer != HookIpc.PROTOCOL_VERSION) {
            lose()
            return@guardOrLose
        }
        state = State.CONNECTED
        sentManifestVersion = version
        if (connections < Long.MAX_VALUE) connections++
        try {
            onConnected(connected)
        } catch (_: Throwable) {
            // The owner's callback is best effort. Without a confirm session requests pass through.
        }
        queueFlush()
    }

    private fun onLost(bindGeneration: Long): Unit = guard(Unit) {
        if (bindGeneration != generation) return@guard
        if (state == State.BINDING || state == State.CONNECTED) lose()
    }

    /**
     * The app process ended, but the bind is still held by the system. The system connects again
     * when the app is back, and that [onConnected] links the channel. So this keeps the bind, goes
     * back to [State.BINDING], and waits for the system's own event. Unbinding here would throw away
     * the system's reconnect and leave the channel waiting for an announce that may never come.
     */
    private fun onSuspended(bindGeneration: Long): Unit = guard(Unit) {
        if (bindGeneration != generation) return@guard
        if (state != State.CONNECTED) return@guard
        val lost = endpoint
        endpoint = null
        try {
            lost?.unlinkToDeath()
        } catch (_: Throwable) {
            // Unlinking is best effort.
        }
        notifyDisconnected()
        state = State.BINDING
    }

    private fun flush(): Unit = guard(Unit) {
        flushQueued.set(false)
        val connected = endpoint ?: return@guard
        if (state != State.CONNECTED) return@guard
        val (version, ids) = manifest()
        if (version != sentManifestVersion) {
            if (!connected.onManifestChanged(ids)) {
                lose()
                return@guard
            }
            sentManifestVersion = version
        }
        val dropped = buffer.droppedTotal
        if (dropped > reportedDrops) {
            if (!connected.onEventsDropped(dropped)) {
                lose()
                return@guard
            }
            reportedDrops = dropped
        }
        var sentEvents = 0
        var sentBytes = 0L
        while (sentEvents < HookIpc.MAX_EVENTS_PER_FLUSH && sentBytes < HookIpc.MAX_BYTES_PER_FLUSH) {
            val event = buffer.poll()
            if (event == null) {
                notifyDrained()
                return@guard
            }
            if (!connected.onEvent(event.channelSeq, event.bytes)) {
                buffer.requeueFirst(event)
                reportDrops()
                lose()
                return@guard
            }
            sentEvents++
            sentBytes += event.bytes.size
        }
        // More events may wait. A new run lets other channel work go first.
        queueFlush()
    }

    /**
     * Ends the current bind, calls [onDisconnected], and goes
     * to [State.WAITING]. Nothing is scheduled: the next availability event binds again. Never
     * throws.
     */
    private fun lose() {
        val lost = endpoint
        endpoint = null
        try {
            lost?.unlinkToDeath()
        } catch (_: Throwable) {
            // Unlinking is best effort.
        }
        try {
            binder.unbind()
        } catch (_: Throwable) {
            // Unbinding is best effort.
        }
        // Callbacks of the ended bind carry the old generation and are ignored.
        generation++
        notifyDisconnected()
        state = State.WAITING
    }

    /** The buffer is empty. When events were lost since the last time, the owner may send them again. */
    private fun notifyDrained() {
        val total = buffer.droppedTotal
        if (total <= drainedAtDrops) return
        drainedAtDrops = total
        try {
            onDrained()
        } catch (_: Throwable) {
            // The owner's callback is best effort.
        }
    }

    /** Tells the owner that the app is gone. A failing callback never stops the channel. */
    private fun notifyDisconnected() {
        try {
            onDisconnected()
        } catch (_: Throwable) {
            // The owner's callback is best effort here.
        }
    }

    private fun manifest(): Pair<Long, List<String>> = synchronized(hookIdsLock) {
        manifestVersion to hookIds.toList()
    }

    /** Reports the drop total to the hook report buffer when it reaches 1, 2, 4, 8 and so on. */
    private fun reportDrops() {
        val total = buffer.droppedTotal
        while (true) {
            val level = nextDropReport.get()
            if (total < level) return
            if (nextDropReport.compareAndSet(level, nextPowerOfTwoAbove(total))) {
                try {
                    reporter.report(HookReport.BackgroundDropped(HookIpc.CHANNEL_REPORT_ID, total))
                } catch (_: Throwable) {
                    // Reports are best effort.
                }
                return
            }
        }
    }

    private inline fun <T> guard(fallback: T, block: () -> T): T = try {
        block()
    } catch (_: Throwable) {
        fallback
    }

    /** For connect steps: an unexpected error ends the bind, so the channel never stays in BINDING. */
    private inline fun guardOrLose(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            lose()
        }
    }

    companion object {
        /** register() result that stands for a failed call. It is neither a version nor a refusal. */
        private const val CALL_FAILED: Int = Int.MIN_VALUE

        internal fun nextPowerOfTwoAbove(value: Long): Long {
            if (value < 1) return 1
            val highest = java.lang.Long.highestOneBit(value)
            return if (highest >= 1L shl 62) Long.MAX_VALUE else highest shl 1
        }
    }
}
