package dev.nightjar.mast.app.wiring.hook

import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.HookAction
import dev.nightjar.mast.dal.api.provider.extra.HookDecision
import dev.nightjar.mast.dal.api.provider.extra.HookDecisionRequest
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyKind
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyTable
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.hook.host.HookConfirmRequest
import dev.nightjar.mast.hook.host.HookProcessInfo
import dev.nightjar.mast.hook.host.PolicyPushResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.PolicySnapshot
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * Connects the app to the hooked processes through the hook hub.
 *
 * - Policy: [pushPolicy] turns the policy table into a hook policy snapshot (see [snapshotOf]).
 *   The link keeps the table that the hub accepted last. [updatePolicy] changes the entries of one
 *   hook in it and pushes the whole table again, because a push replaces the earlier table.
 * - Prompts: [start] sets the hub's confirmation receiver. Each request gets an app-side request
 *   id ([decisionRequests]) and goes to the [HookPromptSink] (the notification). [answer] sends
 *   the decision to the process that asked. A prompt that nobody answers ends when the hook
 *   reports its own time-out (outcome `timed_out_dropped` or `timed_out_allowed`): the oldest prompt goes away, and the
 *   hook has dropped the held operation and asks the app to tell the user. No timer runs in the
 *   app. A prompt that the hook never reports also ends at the next prompt or answer, by event
 *   time ([dropExpired]). The link never allows for the user.
 * - Health: [onHookEvent] takes the manifest events of the hooked processes. [hookStatuses] and
 *   [state] come from the registered processes and their manifests.
 *
 * An answer to an unknown or expired request does nothing.
 */
class HookHubLink(
    private val hub: HookHubPort,
    private val scope: CoroutineScope,
    private val elapsedNanos: () -> Long,
    private val store: HookPolicyStore = HookPolicyStore.NONE,
    private val wallMs: () -> Long = System::currentTimeMillis,
    /** Where the push worker runs its binder call and file write. The app passes the IO dispatcher. */
    private val io: CoroutineContext = EmptyCoroutineContext,
    /**
     * True when a hook framework loaded the module into this app process. Then no linked process
     * means "the hooks link soon" ([HookState.LOADING]), not "no framework" ([HookState.ABSENT]).
     * The app passes [dev.nightjar.mast.hook.host.HookFramework.loadedInThisProcess].
     */
    private val frameworkLoaded: () -> Boolean = { false },
) : HookPolicyChannel {
    /** One prompt that waits for its answer. */
    private class Pending(val sessionId: Long, val confirmId: Long, val expiresAtNanos: Long)

    private val started = AtomicBoolean(false)

    /** The policy that this app pushed before its last restart. The hooked processes still hold it. */
    private val restored: StoredHookPolicy? = store.load()

    @Volatile
    private var acceptedTable: HookPolicyTable? = restored?.table

    /** Written only by the push worker: the parameters of the hooks without a policy kind, by hook id. */
    @Volatile
    private var hookParams: Map<String, Map<String, String>> = restored?.takeIf(::sameBoot)?.params.orEmpty()

    /** The wall time of this boot: the clock now minus the time since boot. */
    private fun bootWallMs(): Long = wallMs() - elapsedNanos() / NANOS_PER_MS

    /**
     * True when [policy] was stored in this boot. Its parameters can hold times of the since-boot
     * clock, which restarts at each boot, so after a reboot they are dropped. The feeders push
     * fresh values. The tolerance covers a small step of the wall clock.
     */
    private fun sameBoot(policy: StoredHookPolicy): Boolean =
        policy.bootWallMs != 0L && kotlin.math.abs(policy.bootWallMs - bootWallMs()) <= BOOT_TOLERANCE_MS

    /** The parameters of the hook [hookId] in the last accepted push, or null when it has none. */
    fun hookParamsOf(hookId: String): Map<String, String>? = hookParams[hookId]
    private val lock = Any()
    private val pending = LinkedHashMap<Long, Pending>()

    /** Prompts that came while no [promptSink] was set. Under [lock]. */
    private val queued = ArrayList<HookPrompt>()

    @Volatile
    private var promptSink: HookPromptSink? = null

    @Volatile
    private var outcomeSink: ((HookOutcomeNote) -> Unit)? = null

    private var nextRequestId = 1L
    private val requests = MutableSharedFlow<HookDecisionRequest>(
        extraBufferCapacity = MAX_PENDING,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override val meta: PluginMeta = PluginMeta(
        id = PLUGIN_ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(LSPOSED_PHONE),
        provides = emptySet(),
    )

    /** The hook health lines of each process, by process name: what the hooked process told in its manifest. */
    private val manifests = MutableStateFlow<Map<String, Map<String, ManifestLine>>>(emptyMap())

    /** The hooked processes that are linked now, one entry per session. */
    val processes: StateFlow<List<HookProcessInfo>> get() = hub.processes

    override val hookStatuses: StateFlow<Map<String, PipelineHealth>> =
        combine(hub.processes, manifests) { processes, lines -> statusesOf(processes, lines) }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    override val state: StateFlow<HookState> =
        combine(hub.processes, hookStatuses) { processes, statuses -> stateOf(processes, statuses, frameworkFlag()) }
            .stateIn(scope, SharingStarted.Eagerly, stateOf(emptyList(), emptyMap(), frameworkFlag()))

    /** The framework flag. A read that throws counts as no framework. */
    private fun frameworkFlag(): Boolean = try {
        frameworkLoaded()
    } catch (_: RuntimeException) {
        false
    }

    /**
     * Starts the prompt receiver and pushes the restored policy again. A second call does nothing.
     * Call it before the announce broadcast.
     */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        hub.setConfirmListener(::onConfirmRequest)
        // Push the restored policy again, so the hub holds it for processes that register later
        // (for example after a reboot), and its version is above the snapshot in the phone process.
        // A change that comes first already pushes the table again, so then nothing is sent.
        if (restored != null) {
            scope.launch {
                submit { draft -> if (draft.table == restored.table) draft.copy(explicitVersion = null) else null }
            }
        }
    }

    /**
     * Sends [table] to the hooks. The hub keeps it for processes that register later. Without a
     * registered process the result is [ControlResult.Unsupported]: no hook applies it now.
     */
    override suspend fun pushPolicy(table: HookPolicyTable, txn: TxnId): ControlResult =
        submit { draft -> draft.copy(table = table, explicitVersion = table.version) }

    /**
     * The table that the hub accepted last, also before an app restart (from the store), or null
     * before the first one. The hub keeps it for processes that register later.
     */
    val currentPolicy: HookPolicyTable? get() = acceptedTable

    private val policyVersion = MutableStateFlow(0L)

    /** Counts the accepted policy tables, so a feeder can wait for a change instead of polling. */
    val policyChanges: StateFlow<Long> = policyVersion

    /**
     * Changes the current table with [change] and pushes the result. The push worker applies each
     * change on the table that the hub accepted last, one push at a time, so a change of one hook
     * keeps the entries of the other hooks. Before the first table the change starts from
     * [BASE_TABLE] (every hook observes only).
     *
     * The new version is above the current one and at least the milliseconds since boot. A hooked
     * process keeps its snapshot when the app restarts and ignores a version that is not higher,
     * so the version must grow across app restarts too.
     */
    suspend fun updatePolicy(txn: TxnId, change: (HookPolicyTable) -> HookPolicyTable): ControlResult =
        submit { draft -> draft.copy(table = change(draft.table), explicitVersion = null) }

    /**
     * Sets the parameters of the hook [hookId] (for example the window of a hook that reads a
     * time), and pushes the current table with them. Null removes them. They go into every later
     * snapshot until they are removed. A hook with a policy kind keeps its mode from the table.
     * A refused push keeps the parameters that the hub has.
     */
    suspend fun setHookParams(hookId: String, params: Map<String, String>?, txn: TxnId): ControlResult =
        submit { draft ->
            val next = if (params == null) draft.params - hookId else draft.params + (hookId to params)
            draft.copy(params = next, explicitVersion = null)
        }

    /**
     * Changes the parameters of the hook [hookId] with [change], which gets the parameters that the
     * push will carry (null: none) and returns the new ones (null removes them). [change] runs in
     * the push worker on the newest parameters, so callers that each change only their own keys
     * never undo each other. A result equal to the input sends nothing and returns
     * [ControlResult.Done]. [change] must be fast and must not call back into the link.
     */
    suspend fun updateHookParams(
        hookId: String,
        change: (Map<String, String>?) -> Map<String, String>?,
    ): ControlResult =
        submit { draft ->
            val now = draft.params[hookId]
            val next = change(now)?.takeIf { it.isNotEmpty() }
            if (next == now?.takeIf { it.isNotEmpty() }) {
                null
            } else {
                val params = if (next == null) draft.params - hookId else draft.params + (hookId to next)
                draft.copy(params = params, explicitVersion = null)
            }
        }

    /**
     * The table and parameters that one push sends. [explicitVersion] is the caller's own version
     * ([pushPolicy]); null gives the next version (see [nextVersion]).
     */
    private data class Draft(
        val table: HookPolicyTable,
        val params: Map<String, Map<String, String>>,
        val explicitVersion: Long?,
    )

    /** One change that waits for its push. [apply] returns null when the change has nothing to send. */
    private class PendingChange(val apply: (Draft) -> Draft?, val done: CompletableDeferred<ControlResult>)

    /** Guards [changes] and [pushing]. Held only for list operations: no I/O, binder call or callback. */
    private val changeLock = Any()

    /** Changes that wait for the next push, in order. Under [changeLock]; bounded by the callers that wait. */
    private val changes = ArrayDeque<PendingChange>()

    /** True while the one push worker runs. Under [changeLock]. */
    private var pushing = false

    /**
     * Queues [apply] and waits for the push that carries it. Only the queue runs under a lock: the
     * binder call to the hub and the file write run in the one push worker, outside any lock and on
     * [io], so a slow hooked process never holds up a policy change.
     *
     * The worker takes every queued change at once, applies them in order on the accepted table and
     * parameters, and pushes the result once. One push at a time keeps the versions in order at the
     * hub, so no change is lost to a stale version. Each change gets the result of the push that
     * carried it. A change whose [apply] throws gets that error and is left out. A change that the
     * worker could not push (the scope ended) gets [ControlResult.Failed] with `cancelled`.
     */
    private suspend fun submit(apply: (Draft) -> Draft?): ControlResult {
        val change = PendingChange(apply, CompletableDeferred())
        val startWorker = synchronized(changeLock) {
            changes.addLast(change)
            if (pushing) {
                false
            } else {
                pushing = true
                true
            }
        }
        if (startWorker) {
            val worker = scope.launch(io) { pushQueued() }
            // Also when the scope ended before the worker ran: no caller waits for ever.
            worker.invokeOnCompletion { cause -> if (cause != null) failQueued(emptyList()) }
        }
        return change.done.await()
    }

    /** The changes that wait for the next push. For tests and diagnostics. */
    fun queuedChanges(): Int = synchronized(changeLock) { changes.size }

    /** Ends every queued change and [inFlight] with `cancelled`, and lets the next change start a worker. */
    private fun failQueued(inFlight: List<PendingChange>) {
        val left = synchronized(changeLock) {
            pushing = false
            changes.toList().also { changes.clear() }
        }
        val stopped = ControlResult.Failed("cancelled")
        (inFlight + left).forEach { it.done.complete(stopped) }
    }

    /** The push worker: runs until the queue is empty. */
    private fun pushQueued() {
        while (true) {
            val batch = synchronized(changeLock) {
                if (changes.isEmpty()) {
                    pushing = false
                    return
                }
                changes.toList().also { changes.clear() }
            }
            try {
                pushBatch(batch)
            } catch (e: CancellationException) {
                failQueued(batch)
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // The hub or the store threw: the changes of this push get the error, as a direct
                // call would. The queued ones go on in the next round.
                batch.forEach { it.done.completeExceptionally(e) }
            } catch (e: Error) {
                batch.forEach { it.done.completeExceptionally(e) }
                failQueued(emptyList())
                throw e
            }
        }
    }

    private fun pushBatch(batch: List<PendingChange>) {
        val base = Draft(acceptedTable ?: BASE_TABLE, hookParams, explicitVersion = null)
        var draft = base
        val carried = ArrayList<PendingChange>(batch.size)
        for (change in batch) {
            val next = try {
                change.apply(draft)
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                change.done.completeExceptionally(e)
                continue
            }
            if (next == null) {
                change.done.complete(ControlResult.Done(HookPolicyTable.encodeAck(base.table.version)))
            } else {
                draft = next
                carried += change
            }
        }
        if (carried.isEmpty()) return
        val table = draft.table.copy(version = draft.explicitVersion ?: nextVersion(base.table))
        val result = push(table, draft.params)
        carried.forEach { it.done.complete(result) }
    }

    /** Above the current version and at least the milliseconds since boot. */
    private fun nextVersion(base: HookPolicyTable): Long {
        val afterBase = if (base.version == Long.MAX_VALUE) Long.MAX_VALUE else base.version + 1
        val sinceBootMs = (elapsedNanos() / NANOS_PER_MS).coerceAtLeast(1L)
        return maxOf(afterBase, sinceBootMs)
    }

    /** Only the push worker calls it, so the pushes and the file writes keep their order. */
    private fun push(table: HookPolicyTable, params: Map<String, Map<String, String>>): ControlResult {
        val snapshot = snapshotOf(table, elapsedNanos(), params) ?: return ControlResult.Failed("invalid_table")
        return when (hub.pushPolicy(snapshot)) {
            PolicyPushResult.ACCEPTED -> {
                hookParams = params
                acceptedTable = table
                policyVersion.value += 1
                // The hooked processes keep this table when the app restarts: remember it too.
                store.save(StoredHookPolicy(table, params, bootWallMs()))
                if (hub.processes.value.isEmpty()) ControlResult.Unsupported else ControlResult.Done(HookPolicyTable.encodeAck(table.version))
            }
            PolicyPushResult.REJECTED_STALE -> ControlResult.Failed("stale_version")
            PolicyPushResult.REJECTED_INVALID -> ControlResult.Failed("invalid_table")
        }
    }

    override fun decisionRequests(): Flow<HookDecisionRequest> = requests.asSharedFlow()

    override suspend fun answer(requestId: Long, decision: HookDecision) {
        val target = synchronized(lock) {
            dropExpired(elapsedNanos())
            pending.remove(requestId)
        } ?: return
        hub.release(target.sessionId, target.confirmId, decision == HookDecision.ALLOW)
        promptSink?.dismiss(requestId)
    }

    /**
     * Sets the receiver that shows each prompt to the user. Prompts that came before it are shown
     * now. Null removes it; prompts then wait for the hook timeout like before.
     */
    fun setPromptSink(sink: HookPromptSink?) {
        val waiting = synchronized(lock) {
            promptSink = sink
            if (sink == null) emptyList() else queued.toList().also { queued.clear() }
        }
        waiting.forEach { sink?.show(it) }
    }

    /**
     * Takes one event of the hook backend from the event bus. A manifest event gives the health of
     * each hook of its process ([ManifestLine]); every other event is ignored. The statuses and the
     * module state follow at once.
     */
    fun onHookEvent(event: NormalizedEvent) {
        val manifest = parseManifest(event)
        if (manifest == null) {
            routeReport(event)
            return
        }
        manifests.update { old ->
            val next = LinkedHashMap(old)
            next.remove(manifest.first) // A new manifest of a process goes last.
            next[manifest.first] = manifest.second
            // Bounded: the oldest process goes first.
            while (next.size > MAX_MANIFEST_PROCESSES) next.remove(next.keys.first())
            next
        }
    }

    /** Sets where the notices of hook outcomes go ([HookOutcomeNote]). */
    fun setOutcomeSink(sink: ((HookOutcomeNote) -> Unit)?) {
        outcomeSink = sink
    }

    /** A hook report that is no manifest: a notice for the user, when the hook asks for one. */
    private fun routeReport(event: NormalizedEvent) {
        if (event.generic_event?.fields?.get(FIELD_OUTCOME) in TIMED_OUT_OUTCOMES) expireOldest()
        HookOutcomeNote.of(event)?.let { note -> outcomeSink?.invoke(note) }
    }

    private fun onConfirmRequest(request: HookConfirmRequest) {
        val (kind, hookId) = CONFIRM_KINDS[request.kind] ?: return // Unknown kind: the hook default applies.
        val details = HookPromptDetails.parse(request.details)
        val now = elapsedNanos()
        val id: Long
        synchronized(lock) {
            dropExpired(now)
            // Bounded: the oldest prompt goes first. Its hook applies the timeout default.
            while (pending.size >= MAX_PENDING) {
                val oldest = pending.keys.first()
                pending.remove(oldest)
                queued.removeAll { it.request.requestId == oldest }
            }
            id = nextRequestId
            nextRequestId = if (id == Long.MAX_VALUE) 1L else id + 1
            pending[id] = Pending(request.sessionId, request.confirmId, now + CONFIRM_TIMEOUT_NANOS)
        }
        val decisionRequest = HookDecisionRequest(
            requestId = id,
            kind = kind,
            hookId = hookId,
            summary = details.subject(kind) ?: kind.name.lowercase(),
            timeout = CONFIRM_TIMEOUT_MS.milliseconds,
        )
        val prompt = HookPrompt(decisionRequest, details)
        requests.tryEmit(decisionRequest)
        // The sink is read again under the lock, so a sink that is set now gets the prompt once.
        val showNow = synchronized(lock) {
            val current = promptSink
            if (current == null && id in pending) queued += prompt
            current
        }
        showNow?.show(prompt)
    }

    /**
     * The hook gave up on its oldest prompt (it reports `timed_out_dropped`): the prompt ends. The
     * notification goes away and a later answer does nothing. The report names no prompt, and every
     * prompt has the same wait, so the oldest one is the one that timed out.
     */
    private fun expireOldest() {
        val id = synchronized(lock) {
            val oldest = pending.keys.firstOrNull() ?: return
            queued.removeAll { it.request.requestId == oldest }
            pending.remove(oldest)
            oldest
        }
        promptSink?.dismiss(id)
    }

    /** Under [lock]. */
    private fun dropExpired(now: Long) {
        val gone = pending.entries.filter { now - it.value.expiresAtNanos >= 0 }
        gone.forEach { entry ->
            pending.remove(entry.key)
            queued.removeAll { it.request.requestId == entry.key }
        }
    }

    companion object {
        const val PLUGIN_ID: String = "hook_policy_channel"

        /** The hook's wait for an answer. After it the hook applies its timeout default. */
        const val CONFIRM_TIMEOUT_MS: Long = 60_000L
        private const val CONFIRM_TIMEOUT_NANOS: Long = CONFIRM_TIMEOUT_MS * 1_000_000L

        /** Prompts that wait at most. */
        const val MAX_PENDING: Int = 64

        private const val NANOS_PER_MS: Long = 1_000_000L

        /** The start of a merge before the first table: no rule, every hook observes only. */
        val BASE_TABLE: HookPolicyTable = HookPolicyTable(version = 0, rules = emptyList(), defaultAction = HookAction.ALLOW)

        private val LSPOSED_PHONE = CapabilityId("sys.lsposed.phone")

        /** The hook id that applies each policy kind. */
        val HOOK_IDS: Map<HookPolicyKind, String> = mapOf(
            HookPolicyKind.ESIM to "esim_confirm",
        )

        /** Confirm kinds of the hooks (IHookSink.onConfirmRequest) with their policy kind and hook id. */
        private val CONFIRM_KINDS: Map<Int, Pair<HookPolicyKind, String>> = mapOf(
            301 to (HookPolicyKind.ESIM to "esim_confirm"),
            302 to (HookPolicyKind.ESIM to "esim_confirm"),
        )

        private const val FIELD_OUTCOME: String = "outcome"

        /** The outcomes that the hook reports when nobody answered its prompt in time (dropped or allowed). */
        private val TIMED_OUT_OUTCOMES: Set<String?> = setOf("timed_out_dropped", "timed_out_allowed")

        /** The most hooked processes whose manifest the link keeps. */
        const val MAX_MANIFEST_PROCESSES: Int = 32

        /** The process of the telephony hooks. The module counts as active only when it is registered. */
        const val PHONE_PROCESS: String = "com.android.phone"

        /**
         * The hook policy snapshot of [table], or null when its version is not positive.
         *
         * The snapshot has one mode per hook, so each kind gets the action of its first rule with an
         * empty match key, else the table default. Each rule with a match key (the first one per
         * key) goes to the entry of its hook as the parameter `match.<key>` with the value
         * `observe`, `confirm` or `block`; a hook that reads such rows uses them before the
         * kind-wide mode, and other hooks ignore them.
         * ALLOW observes, PROMPT confirms, BLOCK blocks. Each entry of [extras] (hook id to
         * parameters) gives its parameters to the entry of that hook: a hook with a policy kind
         * keeps its mode, and a hook without a kind gets one observe-mode entry.
         */
        fun snapshotOf(
            table: HookPolicyTable,
            createdNanos: Long,
            extras: Map<String, Map<String, String>> = emptyMap(),
        ): PolicySnapshot? {
            if (table.version <= 0) return null
            val hooks = HookPolicyKind.entries.mapNotNull { kind ->
                val hookId = HOOK_IDS[kind] ?: return@mapNotNull null
                val action = table.rules.firstOrNull { it.kind == kind && it.match.isEmpty() }?.action
                    ?: table.defaultAction
                val matchParams = table.rules
                    .filter { it.kind == kind && it.match.isNotEmpty() }
                    .distinctBy { it.match }
                    .associate { "$MATCH_PARAM_PREFIX${it.match}" to modeWire(it.action) }
                PolicySnapshot.HookPolicy(
                    hook_id = hookId,
                    mode = modeOf(action),
                    params = paramsOf(matchParams + extras[hookId].orEmpty()),
                )
            }
            val kindHooks = HOOK_IDS.values.toSet()
            val extraHooks = extras.filterKeys { it !in kindHooks }.map { (hookId, params) ->
                PolicySnapshot.HookPolicy(
                    hook_id = hookId,
                    mode = PolicySnapshot.Mode.MODE_OBSERVE,
                    params = paramsOf(params),
                )
            }
            return PolicySnapshot(
                version = table.version,
                created_elapsed_ns = createdNanos,
                hooks = hooks + extraHooks,
                confirm_timeout_ms = CONFIRM_TIMEOUT_MS.toInt(),
            )
        }

        private fun paramsOf(params: Map<String, String>?): List<PolicySnapshot.Param> =
            params.orEmpty().map { (key, value) -> PolicySnapshot.Param(key = key, value_ = value) }

        /** The prefix of a match rule parameter in a hook entry. */
        const val MATCH_PARAM_PREFIX: String = "match."

        /** How far the wall-clock boot time may move between two reads and still be the same boot. */
        private const val BOOT_TOLERANCE_MS: Long = 60_000L

        private fun modeWire(action: HookAction): String = when (action) {
            HookAction.ALLOW -> "observe"
            HookAction.PROMPT -> "confirm"
            HookAction.BLOCK -> "block"
        }

        private fun modeOf(action: HookAction): PolicySnapshot.Mode = when (action) {
            HookAction.ALLOW -> PolicySnapshot.Mode.MODE_OBSERVE
            HookAction.PROMPT -> PolicySnapshot.Mode.MODE_CONFIRM
            HookAction.BLOCK -> PolicySnapshot.Mode.MODE_BLOCK
        }

        /** The generic event type of the hook manifest. */
        const val MANIFEST_EVENT_TYPE: String = "hook_manifest"

        private const val MANIFEST_FIELD_PREFIX = "hook."
        private const val MANIFEST_PROCESS_FIELD = "process"
        private const val FAILURES_PREFIX = "failures="

        /**
         * The process name and the hook lines of a manifest event, or null for any other event or a
         * manifest without a process name. A line that does not parse is left out.
         */
        fun parseManifest(event: NormalizedEvent): Pair<String, Map<String, ManifestLine>>? {
            val generic = event.generic_event ?: return null
            if (generic.type != MANIFEST_EVENT_TYPE) return null
            val process = generic.fields[MANIFEST_PROCESS_FIELD]?.takeIf { it.isNotBlank() } ?: return null
            val lines = LinkedHashMap<String, ManifestLine>()
            for ((key, value) in generic.fields) {
                if (!key.startsWith(MANIFEST_FIELD_PREFIX)) continue
                val id = key.removePrefix(MANIFEST_FIELD_PREFIX)
                val parts = value.split(';')
                val state = ManifestState.entries.firstOrNull { it.wire == parts.firstOrNull() } ?: continue
                val failures = parts.drop(1).firstOrNull { it.startsWith(FAILURES_PREFIX) }
                    ?.removePrefix(FAILURES_PREFIX)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                lines[id] = ManifestLine(state, failures)
            }
            return process to lines
        }

        /**
         * The health of [id] from its manifest line. A hook that registered but has no manifest line
         * yet counts as OK: the registration lists the hooks that installed, and the manifest comes
         * after it. A killed hook is DISABLED with the detail `killed` (the user switched it off).
         */
        fun healthOf(id: String, line: ManifestLine?): PipelineHealth {
            val (state, detail) = when {
                line == null -> PipelineHealth.State.STATE_OK to ""
                line.state == ManifestState.UNRESOLVED -> PipelineHealth.State.STATE_DOWN to DETAIL_UNRESOLVED
                line.state == ManifestState.DISABLED -> PipelineHealth.State.STATE_DOWN to "disabled"
                line.state == ManifestState.KILLED -> PipelineHealth.State.STATE_DISABLED to "killed"
                line.failures > 0L -> PipelineHealth.State.STATE_DEGRADED to "failures"
                else -> PipelineHealth.State.STATE_OK to ""
            }
            return PipelineHealth(
                component = PipelineHealth.Component.COMPONENT_HOOK,
                component_id = id,
                state = state,
                detail_code = detail,
            )
        }

        /**
         * One status per hook id of the registered [processes], sorted by id. A hook id that runs in
         * several processes appears once, with the best health of them: it works when one copy works.
         * [manifests] gives the health lines by process name.
         */
        fun statusesOf(
            processes: List<HookProcessInfo>,
            manifests: Map<String, Map<String, ManifestLine>> = emptyMap(),
        ): Map<String, PipelineHealth> {
            val best = HashMap<String, PipelineHealth>()
            for (process in processes) {
                for (id in process.hookIds) {
                    val health = healthOf(id, manifests[process.processName]?.get(id))
                    val kept = best[id]
                    if (kept == null || rank(health.state) < rank(kept.state)) best[id] = health
                }
            }
            return best.toSortedMap()
        }

        /** The detail code of a hook whose target does not exist on this firmware. */
        const val DETAIL_UNRESOLVED: String = "unresolved"

        private fun rank(state: PipelineHealth.State): Int = when (state) {
            PipelineHealth.State.STATE_OK -> 0
            PipelineHealth.State.STATE_DEGRADED -> 1
            else -> 2
        }

        /**
         * The state of the hook module.
         * - ABSENT: no hooked process is registered, and the framework did not load the module into
         *   the app process ([frameworkLoaded] false): no framework, or the module is not enabled.
         * - LOADING: processes are registered, but the phone process is not, or it has not listed a
         *   hook yet. Also no process registered yet while the framework loaded the module into the
         *   app process: the hooked processes link on their own events after the app start.
         * - DEGRADED: the phone process runs, and a hook is down, degraded or switched off by itself.
         *   A hook that the user switched off does not count: that is a choice. A hook whose target
         *   does not exist on this firmware (unresolved) does not count either: that is a limit of
         *   this phone, not a fault. The hook's own status still says it is not ready.
         * - ACTIVE: the phone process runs and its hooks work.
         */
        fun stateOf(
            processes: List<HookProcessInfo>,
            statuses: Map<String, PipelineHealth>,
            frameworkLoaded: Boolean = false,
        ): HookState {
            if (processes.isEmpty()) return if (frameworkLoaded) HookState.LOADING else HookState.ABSENT
            if (processes.none { it.processName == PHONE_PROCESS }) return HookState.LOADING
            val broken = statuses.values.any {
                it.state == PipelineHealth.State.STATE_DEGRADED ||
                    (it.state == PipelineHealth.State.STATE_DOWN && it.detail_code != DETAIL_UNRESOLVED) ||
                    (it.state == PipelineHealth.State.STATE_DISABLED && it.detail_code != "killed")
            }
            return if (broken) HookState.DEGRADED else HookState.ACTIVE
        }
    }
}

/** One hook of a manifest: the state the hooked process gave it and its failure count. */
data class ManifestLine(val state: ManifestState, val failures: Long)

/** The state of a hook in the manifest of its process. */
enum class ManifestState(val wire: String) {
    ACTIVE("active"),
    UNRESOLVED("unresolved"),
    DISABLED("disabled"),
    KILLED("killed"),
}
