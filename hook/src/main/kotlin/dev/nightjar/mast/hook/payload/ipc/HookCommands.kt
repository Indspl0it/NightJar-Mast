package dev.nightjar.mast.hook.payload.ipc

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Status values of a command answer. The same values as the IHookSink COMMAND_ constants; a JVM
 * test checks that they stay equal.
 */
object HookCommandStatus {
    const val OK: Int = 0

    /** No plug-in in the hook process handles the kind. */
    const val UNSUPPORTED: Int = 1

    // Status 2 is reserved and never sent.

    /** The command ran and failed, or its result was too large. */
    const val FAILED: Int = 3

    /** The payload is missing, too large or not valid for the kind. */
    const val INVALID: Int = 4

    /** Too many commands wait in the hook process. Nothing ran. */
    const val BUSY: Int = 5

    /** True for a value that a hook process may send. */
    fun isWireStatus(status: Int): Boolean = status in OK..BUSY && status != 2
}

/**
 * The revert flag of a command kind. The app sets [REVERT_FLAG] in the kind of a command that
 * undoes an earlier NightJar change. The router sends it to the revert handler of the base kind
 *.
 */
object HookCommandKinds {
    const val REVERT_FLAG: Int = 0x4000_0000

    /** True when [kind] carries the revert flag. */
    fun isRevert(kind: Int): Boolean = kind > 0 && kind and REVERT_FLAG != 0

    /** [kind] without the revert flag. */
    fun baseKind(kind: Int): Int = kind and REVERT_FLAG.inv()

    /** The revert kind of [kind]. */
    fun revertOf(kind: Int): Int = kind or REVERT_FLAG
}

/** The answer of a command handler: a [HookCommandStatus] value and the protobuf result bytes. */
class HookCommandReply(val status: Int, result: ByteArray = ByteArray(0)) {
    private val bytes = result.copyOf()

    /** A copy of the result bytes. */
    val result: ByteArray get() = bytes.copyOf()

    internal val size: Int get() = bytes.size

    internal fun resultBytes(): ByteArray = bytes

    companion object {
        fun ok(result: ByteArray = ByteArray(0)): HookCommandReply = HookCommandReply(HookCommandStatus.OK, result)

        fun failed(): HookCommandReply = HookCommandReply(HookCommandStatus.FAILED)

        fun invalid(): HookCommandReply = HookCommandReply(HookCommandStatus.INVALID)
    }
}

/**
 * Runs one command kind in the hook process. It runs on the command thread of the process, never
 * on a binder thread, and may block for a short time (for example for a call into the phone
 * service). A throw becomes [HookCommandStatus.FAILED].
 */
fun interface HookCommandHandler {
    fun run(payload: ByteArray): HookCommandReply
}

/**
 * The command handlers of one hook process: a map from kind to handler. A plug-in registers its
 * kinds once, from its install or static entry point.
 */
class HookCommandRegistry {
    internal class Entry(val handler: HookCommandHandler, val revert: HookCommandHandler?)

    private val entries = ConcurrentHashMap<Int, Entry>()

    /**
     * Registers [handler] for [kind]. [revert] runs the kind with
     * [HookCommandKinds.REVERT_FLAG]. Without [revert] a revert kind is unsupported.
     *
     * Returns false when [kind] is 0 or less, carries the revert flag, or another handler has it.
     */
    fun register(
        kind: Int,
        revert: HookCommandHandler? = null,
        handler: HookCommandHandler,
    ): Boolean {
        if (kind <= 0 || kind and HookCommandKinds.REVERT_FLAG != 0) return false
        return entries.putIfAbsent(kind, Entry(handler, revert)) == null
    }

    /** Removes the handler of [kind] when it is [handler]. */
    fun unregister(kind: Int, handler: HookCommandHandler): Boolean =
        entries[kind]?.takeIf { it.handler === handler }?.let { entries.remove(kind, it) } ?: false

    /** The registered kinds, sorted. */
    fun kinds(): List<Int> = entries.keys.sorted()

    internal fun find(kind: Int): Entry? = entries[kind]
}

/** Where the answers go: the IHookSink of the connected app. */
internal fun interface CommandResultSink {
    fun send(requestId: Long, status: Int, result: ByteArray): Boolean
}

/**
 * Routes each IHookControl.runCommand() call to the handler of its kind and sends the answer.
 *
 * - An unknown kind gets [HookCommandStatus.UNSUPPORTED].
 * - A missing or too large payload gets [HookCommandStatus.INVALID].
 * - A kind with [HookCommandKinds.REVERT_FLAG] goes to the revert handler of its base kind.
 *   Without a revert handler it is unsupported.
 * - At most [maxQueued] commands wait or run; more get [HookCommandStatus.BUSY].
 * - A result larger than [HookIpc.MAX_COMMAND_RESULT_BYTES] or a status that is not a wire value
 *   becomes [HookCommandStatus.FAILED].
 *
 * An answer goes only to the app session in which the call arrived. When the app is lost or a new
 * session starts, older answers are dropped and the app side times out. Never throws.
 */
internal class HookCommandRouter(
    private val registry: HookCommandRegistry,
    private val scheduler: ChannelScheduler,
    private val maxQueued: Int = HookIpc.MAX_QUEUED_COMMANDS,
) {
    private val lock = Any()
    private var sink: CommandResultSink? = null
    private var session = 0L
    private val queued = AtomicInteger()

    /** A new app session starts. Answers go to [target] from now on. */
    fun onAppConnected(target: CommandResultSink) {
        synchronized(lock) {
            session++
            sink = target
        }
    }

    /** The app is lost. Answers of earlier calls are dropped. */
    fun onAppLost() {
        synchronized(lock) {
            session++
            sink = null
        }
    }

    /** One call that passed the caller check. [requestId] is greater than 0. */
    fun onCommand(requestId: Long, kind: Int, payload: ByteArray?) {
        val token = synchronized(lock) { session }
        try {
            route(token, requestId, kind, payload)
        } catch (_: Throwable) {
            reply(token, requestId, HookCommandStatus.FAILED)
        }
    }

    private fun route(token: Long, requestId: Long, kind: Int, payload: ByteArray?) {
        if (payload == null || payload.size > HookIpc.MAX_COMMAND_PAYLOAD_BYTES) {
            return reply(token, requestId, HookCommandStatus.INVALID)
        }
        val revert = HookCommandKinds.isRevert(kind)
        val entry = registry.find(HookCommandKinds.baseKind(kind))
            ?: return reply(token, requestId, HookCommandStatus.UNSUPPORTED)
        val handler = (if (revert) entry.revert else entry.handler)
            ?: return reply(token, requestId, HookCommandStatus.UNSUPPORTED)
        if (queued.incrementAndGet() > maxQueued) {
            queued.decrementAndGet()
            return reply(token, requestId, HookCommandStatus.BUSY)
        }
        val copy = payload.copyOf()
        val started = scheduler.execute {
            try {
                run(token, requestId, handler, copy)
            } finally {
                queued.decrementAndGet()
            }
        }
        if (!started) {
            queued.decrementAndGet()
            reply(token, requestId, HookCommandStatus.FAILED)
        }
    }

    private fun run(
        token: Long,
        requestId: Long,
        handler: HookCommandHandler,
        payload: ByteArray,
    ) {
        val answer = try {
            handler.run(payload)
        } catch (_: Throwable) {
            HookCommandReply.failed()
        }
        when {
            !HookCommandStatus.isWireStatus(answer.status) -> reply(token, requestId, HookCommandStatus.FAILED)
            answer.size > HookIpc.MAX_COMMAND_RESULT_BYTES -> reply(token, requestId, HookCommandStatus.FAILED)
            else -> reply(token, requestId, answer.status, answer.resultBytes())
        }
    }

    private fun reply(token: Long, requestId: Long, status: Int, result: ByteArray = EMPTY) {
        val target = synchronized(lock) { if (session == token) sink else null } ?: return
        try {
            target.send(requestId, status, result)
        } catch (_: Throwable) {
            // The app side times out.
        }
    }

    private companion object {
        val EMPTY = ByteArray(0)
    }
}

/**
 * The command registry and router of this process. Plug-ins call [register] from their install or
 * static entry point. JVM tests build their own [HookCommandRegistry] and [HookCommandRouter].
 */
object HookCommands {
    /** The handlers of this process. */
    val registry: HookCommandRegistry = HookCommandRegistry()

    internal val router: HookCommandRouter by lazy {
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "nj-hook-cmd").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
        HookCommandRouter(registry, ExecutorChannelScheduler(executor))
    }

    /** See [HookCommandRegistry.register]. */
    fun register(
        kind: Int,
        revert: HookCommandHandler? = null,
        handler: HookCommandHandler,
    ): Boolean = registry.register(kind, revert, handler)
}
