package dev.nightjar.mast.hook.host

import dev.nightjar.mast.hook.ipc.IHookControl
import dev.nightjar.mast.hook.payload.health.HookHealthState
import dev.nightjar.mast.hook.payload.health.HookManifestEvents
import dev.nightjar.mast.hook.payload.ipc.HookCommandKinds
import dev.nightjar.mast.hook.payload.ipc.HookEventRules
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PolicySnapshot
import java.security.SecureRandom

/** One registered hooked process, as the app sees it. */
data class HookProcessInfo(
    /**
     * UID of the process. Several hooked processes can share a UID (the system server and an OEM
     * service in UID 1000, the phone and the RIL tunnel in UID 1001). Each one has its own session,
     * so use [sessionId] to name one process. A new register() with the same UID and the same
     * process name replaces the older session (a restart).
     */
    val uid: Int,
    /** The process name that the hook sent. */
    val processName: String,
    /** The peer package that passed the caller check for [uid]. */
    val peerPackage: String,
    /** Hook ids that installed in the process. Empty when the process sent none. */
    val hookIds: List<String>,
    /** Events that the app accepted from the process. */
    val eventsAccepted: Long,
    /** Events that the process dropped while its buffer was full, as it reported. */
    val droppedByHook: Long,
    /** Events missing between channel sequence numbers. */
    val sequenceGaps: Long,
    /** Events that the app refused: too large, not decodable, or a source or backend that hooks do not produce. */
    val eventsRefused: Long,
    /** The session of this process. It names the process for [HookHub.runCommandOnSession] and [HookHub.releaseSession]. */
    val sessionId: Long = 0,
    /**
     * The health state of each plug-in, from the last manifest event of the process, by hook id.
     * Empty until the first manifest event. The hub keeps it for every process, also while no
     * observation run listens to the events.
     */
    val hookStates: Map<String, HookHealthState> = emptyMap(),
)

/** A held operation that a hook wants the user to decide. The app answers with [HookHub.release]. */
data class HookConfirmRequest(
    val uid: Int,
    val processName: String,
    val confirmId: Long,
    val kind: Int,
    val details: ByteArray,
    /** The session of the process that asked. Answer with [HookHub.releaseSession]. */
    val sessionId: Long = 0,
) {
    override fun equals(other: Any?): Boolean = other is HookConfirmRequest &&
        uid == other.uid && processName == other.processName && confirmId == other.confirmId &&
        kind == other.kind && details.contentEquals(other.details) && sessionId == other.sessionId

    override fun hashCode(): Int =
        ((uid * 31 + processName.hashCode()) * 31 + confirmId.hashCode()) * 31 + kind +
            details.contentHashCode() + sessionId.hashCode()
}

/**
 * The answer to [HookHub.runCommand]: a status and the protobuf result bytes of the command.
 *
 * The values 0 to 5 come from the hook process (the IHookSink COMMAND_ values). The negative values
 * come from the app side: the command got no answer from the hook process.
 */
class HookCommandResult(val status: Int, result: ByteArray = ByteArray(0)) {
    private val bytes = result.copyOf()

    /** A copy of the result bytes. Empty when the command has no result. */
    val result: ByteArray get() = bytes.copyOf()

    val isOk: Boolean get() = status == OK

    override fun equals(other: Any?): Boolean =
        other is HookCommandResult && status == other.status && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = status * 31 + bytes.contentHashCode()

    override fun toString(): String = "HookCommandResult(status=$status, bytes=${bytes.size})"

    companion object {
        const val OK: Int = 0

        /** No plug-in in the hook process handles the kind. */
        const val UNSUPPORTED: Int = 1

        // Status 2 is reserved and never sent.

        /** The command ran and failed, or the hook sent a status that is not known. */
        const val FAILED: Int = 3

        /** The payload is missing, too large or not valid for the kind. */
        const val INVALID: Int = 4

        /** Too many commands wait in the hook process. Nothing ran. */
        const val BUSY: Int = 5

        /** No answer came in the time limit. The command may have run. */
        const val TIMEOUT: Int = -1

        /** No hooked process with that UID is registered. Nothing was sent. */
        const val NOT_REGISTERED: Int = -2

        /** The hooked process died or registered again before it answered. The command may have run. */
        const val CONNECTION_LOST: Int = -3

        /** The call did not reach the hooked process. Nothing ran. */
        const val NOT_SENT: Int = -4

        /** Too many commands wait for an answer in the app. Nothing was sent. */
        const val TOO_MANY_PENDING: Int = -5
    }
}

/** The result of [HookHub.pushPolicy]. */
enum class PolicyPushResult {
    /** The snapshot is stored and sent to every registered process. */
    ACCEPTED,

    /** The version is not higher than the version of the stored snapshot. Nothing changed. */
    REJECTED_STALE,

    /** The snapshot breaks a limit: version 0, too many hooks, a repeated or bad hook id, or too large. */
    REJECTED_INVALID,
}

/**
 * The app side of the hook channel. The hook sink binder calls the `on` methods with the binder
 * caller's UID. The app calls [pushPolicy], [setKillSwitches] and
 * [release].
 *
 * Every call from a hooked process passes the caller check first ([SinkCallerPolicy]). One-way
 * calls carry no caller PID, and several hooked processes can share a UID. So register() gives each
 * process its own session binder, and the hub keys the process by that session. A call counts only
 * when it comes through the session binder and from the UID that registered it. Only sessions that
 * registered may send events, manifest changes and confirmation requests.
 *
 * Trust: a peer that passes the caller check is trusted with the whole sink. The check is by UID,
 * so any code in the same UID as a hooked package is trusted too. Same UID is trusted.
 *
 * The app keeps the last policy snapshot and kill switches, and sends them to
 * each process when it registers, so the hooks can decide locally without a round trip.
 *
 * Thread safe: binder threads call it in parallel. Calls into hooked processes run outside the lock.
 */
class HookHub internal constructor(
    private val policy: SinkCallerPolicy,
    private val nanos: () -> Long,
    firstRequestId: Long = randomFirstRequestId(),
) {
    private class Session(
        val id: Long,
        val uid: Int,
        val processName: String,
        val peerPackage: String,
        val control: ControlEndpoint,
        var hookIds: List<String>,
    ) {
        var lastSeq: Long = 0
        var accepted: Long = 0
        var droppedByHook: Long = 0
        var gaps: Long = 0
        var refused: Long = 0
        var hookStates: Map<String, HookHealthState> = emptyMap()
        var trustedUntilNanos: Long = 0

        /** Set by the death link. A session that died before it was stored is removed right after. */
        @Volatile
        var dead: Boolean = false

        fun info() = HookProcessInfo(
            uid, processName, peerPackage, hookIds, accepted, droppedByHook, gaps, refused, id, hookStates,
        )
    }

    /** A command that waits for its answer. Only [session] may answer it. */
    private class PendingCommand(val session: Session, val answer: CompletableDeferred<HookCommandResult>)

    private val lock = Any()
    private val sessions = HashMap<Long, Session>()
    private var nextSessionId: Long = 1L
    private val pendingCommands = HashMap<Long, PendingCommand>()
    private var nextRequestId: Long = firstRequestId.coerceAtLeast(1L)
    private var snapshotBytes: ByteArray? = null
    private var snapshotVersion: Long = 0
    private var killAllOff: Boolean = false
    private var killOffIds: List<String> = emptyList()

    @Volatile
    private var eventListener: ((uid: Int, event: NormalizedEvent) -> Unit)? = null

    @Volatile
    private var confirmListener: ((HookConfirmRequest) -> Unit)? = null

    @Volatile
    private var processListener: (() -> Unit)? = null

    private val mutableProcesses = MutableStateFlow<List<HookProcessInfo>>(emptyList())

    /** The registered processes, sorted by UID. Updated on register, death and each counter change. */
    val processes: StateFlow<List<HookProcessInfo>> = mutableProcesses.asStateFlow()

    /** Sets the receiver of accepted events. One receiver; null removes it. Events without a receiver are dropped. */
    fun setEventListener(listener: ((uid: Int, event: NormalizedEvent) -> Unit)?) {
        eventListener = listener
    }

    /**
     * True when the user set the hook [hookId] to off with the kill switches that the app sent
     * ([setKillSwitches]), or set every hook to off.
     */
    fun isHookSwitchedOff(hookId: String): Boolean = synchronized(lock) { killAllOff || hookId in killOffIds }

    /** Sets a callback that runs after each change of [processes]. One callback; null removes it. */
    fun setProcessListener(listener: (() -> Unit)?) {
        processListener = listener
    }

    /**
     * Sets the receiver of confirmation requests. Without a receiver the app does not answer, and
     * the hook applies the operation's timeout default.
     */
    fun setConfirmListener(listener: ((HookConfirmRequest) -> Unit)?) {
        confirmListener = listener
    }

    // ------------------------------------------------------------------ calls from hooked processes

    /**
     * IHookSink.register(). Returns the protocol version, or [HostLimits.REGISTER_REJECTED]. The
     * session binder path uses [open], which also gives the session.
     */
    internal fun register(
        callingUid: Int,
        control: ControlEndpoint?,
        processName: String?,
        hookManifest: Array<out String?>?,
    ): Int = if (open(callingUid, control, processName, hookManifest) > 0L) {
        HostLimits.PROTOCOL_VERSION
    } else {
        HostLimits.REGISTER_REJECTED
    }

    /**
     * Opens the session of one hooked process. Returns its session id, or 0 when the register is
     * refused. Processes of one UID get one session each. A new session with the same UID and the
     * same process name replaces the older one (a restart).
     */
    internal fun open(
        callingUid: Int,
        control: ControlEndpoint?,
        processName: String?,
        hookManifest: Array<out String?>?,
    ): Long {
        if (control == null) return NO_SESSION
        val peer = policy.acceptedPeer(callingUid) ?: return NO_SESSION
        if (processName == null || !HostLimits.PROCESS_NAME.matches(processName)) return NO_SESSION
        // The RIL tunnel process registers without a manifest. That is valid: it has no hook ids to report.
        val hookIds = validHookIds(hookManifest ?: emptyArray()) ?: return NO_SESSION

        val id = synchronized(lock) { nextSessionId.also { nextSessionId = if (it == Long.MAX_VALUE) 1L else it + 1 } }
        val session = Session(id, callingUid, processName, peer, control, hookIds)
        session.trustedUntilNanos = nanos() + HostLimits.TRUST_CACHE_NANOS
        if (!control.linkToDeath { onProcessDied(session) }) return NO_SESSION

        val replaced: Session?
        val snapshot: ByteArray?
        val allOff: Boolean
        val offIds: List<String>
        synchronized(lock) {
            replaced = sessions.values.firstOrNull {
                it.uid == callingUid && it.processName == processName && !it.dead
            }
            replaced?.let { sessions.remove(it.id) }
            sessions[id] = session
            // The process died between the death link and this point: keep nothing of it.
            if (session.dead) sessions.remove(id)
            snapshot = snapshotBytes
            allOff = killAllOff
            offIds = killOffIds
        }
        replaced?.takeIf { !it.control.sameAs(control) }?.control?.unlinkToDeath()
        // Commands sent to the replaced process can no longer be answered.
        replaced?.let { endCommands(it) }
        publish()
        if (session.dead) return NO_SESSION

        // The new process starts from the app's current state.
        control.setKillSwitches(allOff, offIds)
        snapshot?.let { control.setPolicySnapshot(it.copyOf()) }
        return id
    }

    /** The newest live session of [uid], or [NO_SESSION]. For a caller that has only a UID. */
    private fun latestSessionOf(uid: Int): Long = synchronized(lock) {
        sessions.values.filter { it.uid == uid && !it.dead }.maxOfOrNull { it.id } ?: NO_SESSION
    }

    /** The only live session of [uid], or [NO_SESSION] when there is none or more than one. */
    private fun onlySessionOf(uid: Int): Long = synchronized(lock) {
        sessions.values.filter { it.uid == uid && !it.dead }.singleOrNull()?.id ?: NO_SESSION
    }

    /** IHookSink.onManifestChanged() for the newest session of [callingUid]. */
    internal fun onManifestChanged(callingUid: Int, hookManifest: Array<out String?>?) =
        onManifestChanged(latestSessionOf(callingUid), callingUid, hookManifest)

    /** The session binder's onManifestChanged(). The list is complete. A bad list is ignored. */
    internal fun onManifestChanged(sessionId: Long, callingUid: Int, hookManifest: Array<out String?>?) {
        val ids = validHookIds(hookManifest ?: return) ?: return
        val changed = withTrustedSession(sessionId, callingUid) { session ->
            session.hookIds = ids
            true
        }
        if (changed == true) publish()
    }

    /** The session binder's onEvent() for the newest session of [callingUid]. */
    internal fun onEvent(callingUid: Int, channelSeq: Long, normalizedEvent: ByteArray?) =
        onEvent(latestSessionOf(callingUid), callingUid, channelSeq, normalizedEvent)

    /** The session binder's onEvent(). Checks, decodes and passes one event to the event listener. */
    internal fun onEvent(sessionId: Long, callingUid: Int, channelSeq: Long, normalizedEvent: ByteArray?) {
        val event = decode(normalizedEvent)
        val accepted = withTrustedSession(sessionId, callingUid) { session ->
            when {
                event == null -> {
                    session.refused++
                    false
                }
                channelSeq <= session.lastSeq -> false // A repeat or an old event. Counted once already.
                else -> {
                    if (session.lastSeq > 0 && channelSeq > session.lastSeq + 1) {
                        session.gaps += channelSeq - session.lastSeq - 1
                    }
                    session.lastSeq = channelSeq
                    session.accepted++
                    // The health states of the hooks stay in the hub, independent of any listener.
                    event?.let { HookManifestEvents.statesOf(it) }?.let { session.hookStates = it }
                    true
                }
            }
        } ?: return
        publish()
        if (accepted && event != null) {
            try {
                eventListener?.invoke(callingUid, event)
            } catch (_: Exception) {
                // A listener fault must never reach the binder thread.
            }
        }
    }

    /** The session binder's onEventsDropped() for the newest session of [callingUid]. */
    internal fun onEventsDropped(callingUid: Int, droppedTotal: Long) =
        onEventsDropped(latestSessionOf(callingUid), callingUid, droppedTotal)

    /** The session binder's onEventsDropped(). [droppedTotal] is the process total, so only an increase counts. */
    internal fun onEventsDropped(sessionId: Long, callingUid: Int, droppedTotal: Long) {
        if (droppedTotal < 0) return
        val changed = withTrustedSession(sessionId, callingUid) { session ->
            if (droppedTotal > session.droppedByHook) {
                session.droppedByHook = droppedTotal
                true
            } else {
                false
            }
        }
        if (changed == true) publish()
    }

    /** The session binder's onConfirmRequest() for the newest session of [callingUid]. */
    internal fun onConfirmRequest(callingUid: Int, confirmId: Long, kind: Int, details: ByteArray?) =
        onConfirmRequest(latestSessionOf(callingUid), callingUid, confirmId, kind, details)

    /** The session binder's onConfirmRequest(). Passes the request to the confirmation listener. */
    internal fun onConfirmRequest(sessionId: Long, callingUid: Int, confirmId: Long, kind: Int, details: ByteArray?) {
        if (details == null || details.size > HostLimits.MAX_CONFIRM_DETAILS_BYTES) return
        val processName = withTrustedSession(sessionId, callingUid) { it.processName } ?: return
        val request = HookConfirmRequest(callingUid, processName, confirmId, kind, details.copyOf(), sessionId)
        try {
            confirmListener?.invoke(request)
        } catch (_: Exception) {
            // No answer: the hook applies the timeout default.
        }
    }

    /**
     * IHookSink.onCommandResult(). Completes the waiting [runCommand] call with the same request
     * id, only when the answer comes from the process that got the command. Other answers are
     * dropped.
     */
    internal fun onCommandResult(callingUid: Int, requestId: Long, status: Int, result: ByteArray?) =
        onCommandResult(latestSessionOf(callingUid), callingUid, requestId, status, result)

    /** The session binder's onCommandResult(). The answer must come through the session that got the command. */
    internal fun onCommandResult(sessionId: Long, callingUid: Int, requestId: Long, status: Int, result: ByteArray?) {
        val bytes = result ?: ByteArray(0)
        val pending = withTrustedSession(sessionId, callingUid) { session ->
            val waiting = pendingCommands[requestId]
            if (waiting == null || waiting.session !== session) {
                null
            } else {
                pendingCommands.remove(requestId)
                waiting
            }
        } ?: return
        val answer = when {
            bytes.size > HostLimits.MAX_COMMAND_RESULT_BYTES -> HookCommandResult(HookCommandResult.FAILED)
            status !in HookCommandResult.OK..HookCommandResult.BUSY -> HookCommandResult(HookCommandResult.FAILED)
            else -> HookCommandResult(status, bytes)
        }
        pending.answer.complete(answer)
    }

    // ------------------------------------------------------------------ calls from the app

    /**
     * Runs one command of kind [kind] in the hooked process of [uid] and waits for its answer, at
     * most [timeoutMs] (0 or less is [HostLimits.COMMAND_TIMEOUT_MS], at most
     * [HostLimits.MAX_COMMAND_TIMEOUT_MS]). Never throws, except for the cancellation of the
     * caller. An answer counts only when it carries the request id of this call and comes from
     * the process that got the command.
     *
     * Set [revert] for a command that undoes an earlier NightJar change.
     */
    suspend fun runCommand(
        uid: Int,
        kind: Int,
        payload: ByteArray,
        timeoutMs: Long = HostLimits.COMMAND_TIMEOUT_MS,
        revert: Boolean = false,
    ): HookCommandResult {
        // Two processes can share a UID. A command for a UID with more than one session could hit
        // the wrong process, so it is refused. Name the process with runCommandOnSession.
        val sessionId = onlySessionOf(uid)
        if (sessionId == NO_SESSION) return HookCommandResult(HookCommandResult.NOT_REGISTERED)
        return runCommandOnSession(sessionId, kind, payload, timeoutMs, revert)
    }

    /** Same as [runCommand], for the hooked process of [sessionId] (see [HookProcessInfo.sessionId]). */
    suspend fun runCommandOnSession(
        sessionId: Long,
        kind: Int,
        payload: ByteArray,
        timeoutMs: Long = HostLimits.COMMAND_TIMEOUT_MS,
        revert: Boolean = false,
    ): HookCommandResult {
        if (payload.size > HostLimits.MAX_COMMAND_PAYLOAD_BYTES) return HookCommandResult(HookCommandResult.INVALID)
        // A kind that already carries the revert flag is a caller fault: the flag is set only here.
        if (kind <= 0 || HookCommandKinds.isRevert(kind)) return HookCommandResult(HookCommandResult.INVALID)
        val wireKind = if (revert) HookCommandKinds.revertOf(kind) else kind
        val limitMs = if (timeoutMs <= 0L) HostLimits.COMMAND_TIMEOUT_MS else timeoutMs
        val answer = CompletableDeferred<HookCommandResult>()
        val requestId: Long
        val control: ControlEndpoint
        synchronized(lock) {
            val session = sessions[sessionId]?.takeIf { !it.dead }
                ?: return HookCommandResult(HookCommandResult.NOT_REGISTERED)
            if (pendingCommands.size >= HostLimits.MAX_PENDING_COMMANDS) {
                return HookCommandResult(HookCommandResult.TOO_MANY_PENDING)
            }
            requestId = takeRequestId()
            pendingCommands[requestId] = PendingCommand(session, answer)
            control = session.control
        }
        try {
            if (!control.runCommand(requestId, wireKind, payload.copyOf())) {
                return HookCommandResult(HookCommandResult.NOT_SENT)
            }
            return withTimeoutOrNull(limitMs.coerceAtMost(HostLimits.MAX_COMMAND_TIMEOUT_MS)) { answer.await() }
                ?: HookCommandResult(HookCommandResult.TIMEOUT)
        } finally {
            synchronized(lock) {
                if (pendingCommands[requestId]?.answer === answer) pendingCommands.remove(requestId)
            }
        }
    }

    /**
     * Stores [snapshot] and sends it to every registered process. Only a valid snapshot with a
     * higher version than the stored one is accepted.
     */
    fun pushPolicy(snapshot: PolicySnapshot): PolicyPushResult {
        if (snapshot.version <= 0 || snapshot.hooks.size > HostLimits.MAX_POLICY_HOOKS) {
            return PolicyPushResult.REJECTED_INVALID
        }
        val ids = snapshot.hooks.map { it.hook_id }
        if (ids.any { !HostLimits.HOOK_ID.matches(it) } || ids.toSet().size != ids.size) {
            return PolicyPushResult.REJECTED_INVALID
        }
        val bytes = try {
            PolicySnapshot.ADAPTER.encode(snapshot)
        } catch (_: Exception) {
            return PolicyPushResult.REJECTED_INVALID
        }
        if (bytes.size > HostLimits.MAX_SNAPSHOT_BYTES) return PolicyPushResult.REJECTED_INVALID
        val targets = synchronized(lock) {
            if (snapshot.version <= snapshotVersion) return PolicyPushResult.REJECTED_STALE
            snapshotVersion = snapshot.version
            snapshotBytes = bytes
            sessions.values.map { it.control }
        }
        targets.forEach { it.setPolicySnapshot(bytes.copyOf()) }
        return PolicyPushResult.ACCEPTED
    }

    /** Stores the kill switches and sends them to every registered process. Bad hook ids are left out. */
    fun setKillSwitches(allOff: Boolean, offHookIds: Collection<String>) {
        val ids = offHookIds.filter { HostLimits.HOOK_ID.matches(it) }.distinct().sorted()
        // Too many ids cannot be sent as a list, so every hook goes off: the safe direction.
        val off = allOff || ids.size > HostLimits.MAX_HOOK_IDS
        val sent = if (ids.size > HostLimits.MAX_HOOK_IDS) emptyList() else ids
        val targets = synchronized(lock) {
            killAllOff = off
            killOffIds = sent
            sessions.values.map { it.control }
        }
        targets.forEach { it.setKillSwitches(off, sent) }
    }

    /** Answers a confirmation request. Returns false when the process is not registered or the call failed. */
    fun release(uid: Int, confirmId: Long, allow: Boolean): Boolean {
        // A UID with more than one session is ambiguous: use releaseSession.
        val sessionId = onlySessionOf(uid)
        if (sessionId == NO_SESSION) return false
        return releaseSession(sessionId, confirmId, allow)
    }

    /** Answers a confirmation request of the hooked process of [sessionId] (see [HookConfirmRequest.sessionId]). */
    fun releaseSession(sessionId: Long, confirmId: Long, allow: Boolean): Boolean {
        val control = synchronized(lock) { sessions[sessionId]?.takeIf { !it.dead }?.control } ?: return false
        return control.release(confirmId, allow)
    }

    // ------------------------------------------------------------------ internals

    private fun onProcessDied(session: Session) {
        val removed = synchronized(lock) {
            session.dead = true
            if (sessions[session.id] === session) sessions.remove(session.id) else null
        }
        endCommands(session)
        if (removed != null) publish()
    }

    /** Ends every command that waits for an answer from [session]. */
    private fun endCommands(session: Session) {
        val ended = synchronized(lock) {
            val ids = pendingCommands.filterValues { it.session === session }.keys.toList()
            ids.mapNotNull { pendingCommands.remove(it) }
        }
        ended.forEach { it.answer.complete(HookCommandResult(HookCommandResult.CONNECTION_LOST)) }
    }

    /** The next request id. Under [lock]. Ids stay greater than 0. */
    private fun takeRequestId(): Long {
        val id = nextRequestId
        nextRequestId = if (id == Long.MAX_VALUE) 1L else id + 1
        return id
    }

    /**
     * Runs [block] on the session of [uid] when that UID registered and still passes the caller
     * check. A positive check is kept for [HostLimits.TRUST_CACHE_NANOS], so events do not ask
     * the PackageManager each time. Returns null when the caller is refused.
     */
    private fun <T> withTrustedSession(sessionId: Long, uid: Int, block: (Session) -> T): T? {
        val now = nanos()
        val needsCheck = synchronized(lock) {
            val session = sessions[sessionId] ?: return null
            // The session binder can be handed to another process. Only the UID that registered counts.
            if (session.uid != uid) return null
            now - session.trustedUntilNanos >= 0
        }
        if (needsCheck) {
            if (!policy.isAllowed(uid)) return null
            synchronized(lock) { sessions[sessionId]?.trustedUntilNanos = now + HostLimits.TRUST_CACHE_NANOS }
        }
        return synchronized(lock) { sessions[sessionId]?.takeIf { it.uid == uid }?.let(block) }
    }

    private fun decode(bytes: ByteArray?): NormalizedEvent? {
        if (bytes == null || bytes.isEmpty() || bytes.size > HostLimits.MAX_EVENT_BYTES) return null
        val event = try {
            NormalizedEvent.ADAPTER.decode(bytes)
        } catch (_: Exception) {
            return null
        }
        return event.takeIf { HookEventRules.refusal(it) == null }
    }

    /** Publishes the process list. Inside the lock, so a later list never loses to an older one. */
    private fun publish() {
        synchronized(lock) {
            mutableProcesses.value = sessions.values.sortedWith(compareBy({ it.uid }, { it.processName }, { it.id }))
                .map { it.info() }
        }
        try {
            processListener?.invoke()
        } catch (_: Exception) {
            // A listener fault must never reach the binder thread.
        }
    }

    internal companion object {
        /** No session: the register was refused, or no live session matches. */
        const val NO_SESSION: Long = 0L

        /**
         * A random first request id, so the answers that a hook process still sends to an earlier
         * app process cannot match the requests of a new app process.
         */
        fun randomFirstRequestId(): Long = (SecureRandom().nextLong() ushr 2) + 1

        /** The hook ids of a manifest, sorted and without repeats. Null when the list breaks a rule. */
        fun validHookIds(manifest: Array<out String?>): List<String>? {
            if (manifest.size > HostLimits.MAX_HOOK_IDS) return null
            val ids = ArrayList<String>(manifest.size)
            for (id in manifest) {
                if (id == null || !HostLimits.HOOK_ID.matches(id)) return null
                ids += id
            }
            return ids.distinct().sorted()
        }
    }
}
