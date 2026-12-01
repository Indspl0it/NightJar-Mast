package dev.nightjar.mast.hook.payload.ipc

/** Fixed names and limits of the hook channel. */
internal object HookIpc {
    /** Package of the NightJar app. The app is also the LSPosed module. */
    const val APP_PACKAGE: String = "dev.nightjar.mast"

    /** Intent action of the app's exported HookSinkService. */
    const val SINK_ACTION: String = "dev.nightjar.mast.HOOK_SINK"

    /** Same value as IHookSink.PROTOCOL_VERSION. A JVM test checks that the two stay equal. */
    const val PROTOCOL_VERSION: Int = 1

    /** Same value as IHookSink.REGISTER_REJECTED. */
    const val REGISTER_REJECTED: Int = -1

    /** Events kept while the app is not connected. The oldest goes first when the buffer is full. */
    const val EVENT_BUFFER_CAPACITY: Int = 512

    /** Largest encoded event. A binder transaction must stay far below the 1 MB binder buffer. */
    const val MAX_EVENT_BYTES: Int = 64 * 1024

    /** Most hook ids in a manifest or a kill-switch list. */
    const val MAX_HOOK_IDS: Int = 256

    /** Largest policy snapshot that the app may push. */
    const val MAX_SNAPSHOT_BYTES: Int = 256 * 1024

    /** Encoded bytes kept while the app is not connected. The oldest events go first above it. */
    const val MAX_BUFFER_BYTES: Long = 1024L * 1024

    /** Events sent in one flush run before the channel thread yields to other work. */
    const val MAX_EVENTS_PER_FLUSH: Int = 64

    /**
     * Encoded bytes sent in one flush run. The run stops after the event that reaches it, so each
     * run sends at least one event and at most this plus one event.
     */
    const val MAX_BYTES_PER_FLUSH: Long = 128L * 1024

    const val REGISTER_TIMEOUT_MS: Long = 5_000
    /** Hook id used in reports about the channel itself. */
    const val CHANNEL_REPORT_ID: String = "hook_channel"

    /** Largest command payload that the hook process accepts. */
    const val MAX_COMMAND_PAYLOAD_BYTES: Int = 64 * 1024

    /** Largest command result that the hook process sends. */
    const val MAX_COMMAND_RESULT_BYTES: Int = 64 * 1024

    /** Most commands that wait or run at one time in the hook process. */
    const val MAX_QUEUED_COMMANDS: Int = 16
}

/**
 * The app's sink as the channel sees it. The Android implementation wraps the IHookSink binder
 * proxy. Every method returns a failure value instead of throwing.
 */
internal interface SinkEndpoint {
    /** Calls [onDeath] once when the app process dies. Returns false when the binder is already dead. */
    fun linkToDeath(onDeath: () -> Unit): Boolean

    /** Removes the death link. Safe to call more than once. */
    fun unlinkToDeath()

    /**
     * True while the app's binder answers. A death that is not processed yet reads false here, so an
     * announce that arrives first is not dropped.
     */
    fun isAlive(): Boolean = true

    /** IHookSink.register(). Returns the app's answer, or null when the call failed. */
    fun register(processName: String, hookIds: List<String>): Int?

    /** One-way calls. Each returns false when the call did not reach the app. */
    fun onManifestChanged(hookIds: List<String>): Boolean

    fun onEvent(channelSeq: Long, normalizedEvent: ByteArray): Boolean

    fun onEventsDropped(droppedTotal: Long): Boolean

    /**
     * IHookSink.onConfirmRequest(). One-way, so it never blocks the hooked thread that sends it.
     * Returns false when the call did not reach the app.
     */
    fun onConfirmRequest(confirmId: Long, kind: Int, details: ByteArray): Boolean

    /**
     * IHookSink.onCommandResult(). One-way. Returns false when the call did not reach the app.
     * The default reaches nothing, for endpoints that carry no commands.
     */
    fun onCommandResult(requestId: Long, status: Int, result: ByteArray): Boolean = false
}

/** Binds to the app's sink service. The Android implementation uses bindService(). */
internal interface SinkBinder {
    /**
     * Starts a bind. The callbacks may run on any thread, more than once.
     * - [onConnected]: the app's sink is connected. It runs again after a [onSuspended], because the
     *   system keeps the bind and connects again when the app process is back (BIND_AUTO_CREATE).
     * - [onSuspended]: the connection is gone, and the system reconnects it. The bind stays. Do not
     *   unbind: the reconnect is the event that comes next.
     * - [onDisconnected]: the bind is dead (a dead binding, no binder, a start that failed). It
     *   needs an unbind and a new bind on the next availability event.
     * Returns false, without calling any, when the bind could not start (no context yet, app
     * missing, or the system refused).
     */
    fun bind(onConnected: (SinkEndpoint) -> Unit, onSuspended: () -> Unit, onDisconnected: () -> Unit): Boolean

    /**
     * Gives the binder a way to tell the channel that the app may be reachable now: the user
     * unlocked, the app announced itself after a start, or the system server granted the sink. The
     * channel then binds once. There is no timer: a failed bind waits for the next event.
     * Called once, before the first [bind].
     */
    fun onAvailable(listener: () -> Unit) {}

    /**
     * True when the last [bind] could not start because this process has no context yet. No event
     * announces a context, so the channel tries again on its next plug-in activity (an attach or a
     * send), once per activity, never on a timer.
     */
    val waitsForContext: Boolean get() = false

    /** Ends the current bind, if any. Safe to call more than once. */
    fun unbind()
}

/** Why this process can or cannot bind to the app now. */
internal enum class AppReach {
    /** The app's sink service resolves from this process and the user is unlocked. */
    REACHABLE,

    /** The user is not unlocked since boot: the app's credential-protected service cannot start. */
    USER_LOCKED,

    /** A process of a normal app: package visibility hides the NightJar package from it. */
    HIDDEN_BY_VISIBILITY,

    /** A system process (UID below the first app UID) sees every package, so the app is missing. */
    NOT_INSTALLED,
}

/** The decision of [AppReach], without Android classes so JVM tests can check it. */
internal object AppReachRules {
    /** The first UID of an installed app. Processes below it are never filtered by package visibility. */
    const val FIRST_APPLICATION_UID: Int = 10_000

    /**
     * @param callerUid UID of the hooked process.
     * @param userUnlocked True when the user of the process is unlocked. Null when it is unknown.
     * @param serviceResolves True when a lookup that matches direct-boot aware and unaware components
     *   finds the app's sink service. Null when the lookup failed.
     *
     * A lookup that failed counts as reachable, so the bind still runs and reports its own result.
     * A locked user wins over a failed lookup, because a locked user is the usual reason right
     * after boot. The unlocked state is checked first for the same reason.
     */
    fun decide(callerUid: Int, userUnlocked: Boolean?, serviceResolves: Boolean?): AppReach = when {
        userUnlocked == false -> AppReach.USER_LOCKED
        serviceResolves == null -> AppReach.REACHABLE
        serviceResolves -> AppReach.REACHABLE
        callerUid < FIRST_APPLICATION_UID -> AppReach.NOT_INSTALLED
        else -> AppReach.HIDDEN_BY_VISIBILITY
    }
}

/**
 * Resolves the name of the hooked process. `Application.getProcessName()` is empty in the system
 * server, and the app refuses a register() with an empty name, so the system server never linked.
 */
internal object ProcessNameRules {
    const val SYSTEM_UID: Int = 1000
    const val SYSTEM_SERVER: String = "system_server"

    /**
     * The first non-blank name of [candidates] (in order of trust). When none is left and [uid] is
     * the system UID, the process is the system server: the other system UID processes have names.
     * Otherwise empty.
     */
    fun resolve(candidates: List<String?>, uid: Int): String =
        candidates.firstOrNull { !it.isNullOrBlank() }?.trim()
            ?: if (uid == SYSTEM_UID) SYSTEM_SERVER else ""
}

/**
 * The relay through the system server, for a hooked process that cannot find the app itself.
 *
 * A hooked process may not see the NightJar package: package visibility hides it from a normal
 * app, and a hiding module can hide it from any process. Then bindService() and every package
 * lookup of that process fail. The system server always sees the app. So:
 *
 * 1. The system server links to the app the usual way. After it registered, it keeps the app's
 *    sink binder and listens for [REQUEST_ACTION].
 * 2. A hooked process that could not bind sends [REQUEST_ACTION] to the system server.
 * 3. The system server answers with [GRANT_ACTION] to the packages of the sender's UID. The grant
 *    holds the sink binder and the app's UID. Only the system UID is believed ([isFromSystem]).
 * 4. The hooked process registers with that binder. Its own calls to the app need no package lookup.
 *
 * The app still checks each call by the UID of the caller, as for a direct bind, so a process that
 * is not a hook gets nothing from the sink.
 */
internal object SinkRelayRules {
    /**
     * Broadcast options that let the receiver read the sender UID. Without them the receiver's
     * sent-from UID is invalid and every sender check fails closed (API 34).
     */
    fun shareIdentity(): android.os.Bundle =
        android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()

    /**
     * Broadcast from the app to the system server when the app process starts. The system server
     * checks that the sender is the app, links to it again, and grants the sink to every process
     * that asked before. This is the event that re-links the hooks after the app restarted.
     */
    const val ANNOUNCE_ACTION: String = "dev.nightjar.mast.hook.RELAY_ANNOUNCE"

    /**
     * Broadcast from a hooked process to the system server, once per process: "I want the app's
     * sink, now and after each app start".
     */
    const val REQUEST_ACTION: String = "dev.nightjar.mast.hook.RELAY_REQUEST"

    /** Broadcast from the system server to a package: the sink binder and the app UID. */
    const val GRANT_ACTION: String = "dev.nightjar.mast.hook.RELAY_GRANT"

    /** Bundle key of the sink binder in a grant. */
    const val EXTRA_SINK: String = "sink"

    /** Intent key of the bundle in a grant. */
    const val EXTRA_BUNDLE: String = "relay"

    /** Bundle key of the app UID in a grant. */
    const val EXTRA_APP_UID: String = "app_uid"

    /** The package of the system server, the target of a request. */
    const val SYSTEM_PACKAGE: String = "android"

    /** The UID of the system server. */
    const val SYSTEM_UID: Int = 1000

    /** The most packages that one request answers. A UID has few packages. */
    const val MAX_RECIPIENTS: Int = 8

    /** True when a grant that came from [sentFromUid] may be believed. -1 means unknown. */
    fun isFromSystem(sentFromUid: Int): Boolean = sentFromUid == SYSTEM_UID

    /**
     * True when a request from [sentFromUid] may get an answer. UID 1000 is allowed: package
     * visibility hides the app from some system packages that share it (for example an OEM
     * service). The system server itself shares that UID but asks for nothing, so its package
     * [SYSTEM_PACKAGE] never gets a grant (see [recipients]). An unknown sender never asks.
     */
    fun mayAsk(sentFromUid: Int): Boolean = sentFromUid >= SYSTEM_UID

    /**
     * True when a process whose direct bind failed asks the relay. The system server links itself
     * and never asks. A locked user is not a visibility problem: the retry handles it.
     */
    fun asksRelay(isSystemServer: Boolean, reach: AppReach): Boolean = !isSystemServer && reach != AppReach.USER_LOCKED

    /** The packages that get the grant: the distinct, non-blank names of the sender's UID, capped. */
    fun recipients(packages: Array<String>?): List<String> =
        packages.orEmpty().filter { it.isNotBlank() && it != SYSTEM_PACKAGE }.distinct().take(MAX_RECIPIENTS)
}

/** The channel's single thread. All channel state changes run on it. It cannot delay a task. */
internal interface ChannelScheduler {
    /** Queues [task]. Returns false when the scheduler stopped. */
    fun execute(task: () -> Unit): Boolean
}

/** Runs one blocking binder call with a time limit. */
internal interface CallRunner {
    /**
     * Runs [call] and returns its value. Returns null when the call threw, did not end within
     * [timeoutMs], or an earlier call is still running.
     */
    fun <T : Any> call(timeoutMs: Long, call: () -> T): T?
}
