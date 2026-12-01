package dev.nightjar.mast.dal.api.fakes.extra

import dev.nightjar.mast.dal.api.fakes.DEFAULT_TXN_CHECK
import dev.nightjar.mast.dal.api.fakes.FakeCallLog
import dev.nightjar.mast.dal.api.fakes.FakeFault
import dev.nightjar.mast.dal.api.fakes.FakeFaults
import dev.nightjar.mast.dal.api.fakes.READ_BACK_MISMATCH_TEXT
import dev.nightjar.mast.dal.api.fakes.fakeMeta
import dev.nightjar.mast.dal.api.fakes.guardChange
import dev.nightjar.mast.dal.api.fakes.toControlResult
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.HookDecision
import dev.nightjar.mast.dal.api.provider.extra.HookDecisionRequest
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyTable
import dev.nightjar.mast.dal.api.provider.extra.HookState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import nightjar.contract.v1.PipelineHealth

/**
 * An in-memory [HookPolicyChannel] that models the hook module.
 *
 * [pushPolicy] runs these checks in order. A refused or failed push leaves the table unchanged.
 * 1. The hook module is present: [state] is not [HookState.ABSENT], else [ControlResult.Unsupported].
 * 2. The journal transaction is valid ([txnCheck]), else [RefuseReason.NO_TXN].
 * 3. The emergency state is not checked.
 * 4. An injected fault, if any, gives its result. [FakeFault.AppliedButReadBackDiffers] stores
 *    the table and returns [ControlResult.Failed] with [READ_BACK_MISMATCH_TEXT].
 * 5. The hook module has started: [state] is not [HookState.LOADING], else
 *    [RefuseReason.NOT_AVAILABLE].
 * 6. The table version is 0 or more and not lower than the active table version, else
 *    [RefuseReason.PREV_MISMATCH]. The same version again is accepted only with the same table.
 * 7. When [ackOverride] is set, the hook acknowledges that version. A version other than the
 *    pushed one gives [ControlResult.Failed] and the table is not stored.
 *
 * A successful push returns [ControlResult.Done] with the acknowledged version as read-back
 * ([HookPolicyTable.encodeAck]).
 *
 * When the hook module is absent, [hookStatuses] is empty, [decisionRequests] emits nothing and
 * [answer] does nothing.
 *
 * @param initialState The initial hook state.
 */
public class FakeHookPolicyChannel(
    initialState: HookState = HookState.ACTIVE,
    override val meta: PluginMeta = fakeMeta("fake_hook_policy"),
) : HookPolicyChannel {
    private val lock = Any()
    private val stateFlow = MutableStateFlow(initialState)
    private val statusFlow = MutableStateFlow<Map<String, PipelineHealth>>(emptyMap())
    private val requests = MutableSharedFlow<HookDecisionRequest>(extraBufferCapacity = REQUEST_BUFFER)
    private val pending = LinkedHashMap<Long, HookDecisionRequest>()
    private val answered = LinkedHashMap<Long, HookDecision>()
    private var table: HookPolicyTable? = null

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults, keyed by method name. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    /** The journal check. A transaction that fails it is refused with [RefuseReason.NO_TXN]. */
    @Volatile public var txnCheck: (TxnId) -> Boolean = DEFAULT_TXN_CHECK

    /** When not null, the version that the hook acknowledges instead of the pushed one. */
    @Volatile public var ackOverride: Long? = null

    override val state: StateFlow<HookState> = stateFlow.asStateFlow()

    override val hookStatuses: StateFlow<Map<String, PipelineHealth>> = statusFlow.asStateFlow()

    /** The table that the hook module applies now, or null when none was pushed. */
    public val activeTable: HookPolicyTable?
        get() = synchronized(lock) { table }

    /** The answers given so far, by request ID, in answer order. */
    public val answers: Map<Long, HookDecision>
        get() = synchronized(lock) { LinkedHashMap(answered) }

    /** The requests that wait for an answer, by request ID. */
    public val pendingRequests: Map<Long, HookDecisionRequest>
        get() = synchronized(lock) { LinkedHashMap(pending) }

    /**
     * Sets the hook state. [HookState.ABSENT] also clears the hook statuses, the pending requests
     * and the active table, as an uninstalled hook module keeps nothing.
     */
    public fun setState(newState: HookState) {
        synchronized(lock) {
            if (newState == HookState.ABSENT) {
                statusFlow.value = emptyMap()
                pending.clear()
                table = null
            }
            stateFlow.value = newState
        }
    }

    /** Sets the health of hook [hookId]. Ignored while the hook module is absent. */
    public fun setHookStatus(hookId: String, health: PipelineHealth) {
        require(hookId.isNotBlank()) { "A hook ID cannot be blank" }
        synchronized(lock) {
            if (stateFlow.value == HookState.ABSENT) return
            statusFlow.value = statusFlow.value + (hookId to health)
        }
    }

    /**
     * Makes a hook ask the user. Returns false and emits nothing when the hook module is absent,
     * the request ID is already pending, or [MAX_PENDING] requests already wait. The flow does not
     * replay: start to collect [decisionRequests] before the request is made.
     */
    public fun emitRequest(request: HookDecisionRequest): Boolean = synchronized(lock) {
        if (stateFlow.value == HookState.ABSENT) return false
        if (request.requestId in pending || pending.size >= MAX_PENDING) return false
        if (!requests.tryEmit(request)) return false
        pending[request.requestId] = request
        true
    }

    /** Ends the wait for [requestId] without an answer: the hook applied the table default. */
    public fun timeOut(requestId: Long): Boolean = synchronized(lock) { pending.remove(requestId) != null }

    override suspend fun pushPolicy(table: HookPolicyTable, txn: TxnId): ControlResult {
        callLog.record("pushPolicy", table, txn)
        if (stateFlow.value == HookState.ABSENT) return ControlResult.Unsupported
        guardChange(txn, txnCheck)?.let { return it }
        val fault = faults.take("pushPolicy")
        if (fault != null && fault !is FakeFault.AppliedButReadBackDiffers) return fault.toControlResult()
        return synchronized(lock) { applyLocked(table, fault != null) }
    }

    private fun applyLocked(pushed: HookPolicyTable, readBackDiffers: Boolean): ControlResult {
        when (stateFlow.value) {
            HookState.ABSENT -> return ControlResult.Unsupported
            HookState.LOADING -> return ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "the hook module is starting")
            HookState.ACTIVE, HookState.DEGRADED -> Unit
        }
        val active = table
        if (pushed.version < 0) {
            return ControlResult.Refused(RefuseReason.PREV_MISMATCH, "a table version cannot be negative")
        }
        if (active != null && pushed.version < active.version) {
            return ControlResult.Refused(
                RefuseReason.PREV_MISMATCH,
                "the hook applies the newer version ${active.version}",
            )
        }
        if (active != null && pushed.version == active.version && pushed != active) {
            return ControlResult.Refused(
                RefuseReason.PREV_MISMATCH,
                "version ${active.version} already has other rules",
            )
        }
        if (readBackDiffers) {
            table = pushed
            return ControlResult.Failed(READ_BACK_MISMATCH_TEXT)
        }
        val acked = ackOverride ?: pushed.version
        if (acked != pushed.version) {
            return ControlResult.Failed("the hook acknowledged version $acked, not ${pushed.version}")
        }
        table = pushed
        return ControlResult.Done(readBack = HookPolicyTable.encodeAck(acked))
    }

    override fun decisionRequests(): Flow<HookDecisionRequest> = requests.asSharedFlow()

    override suspend fun answer(requestId: Long, decision: HookDecision) {
        callLog.record("answer", requestId, decision)
        synchronized(lock) {
            if (stateFlow.value == HookState.ABSENT) return
            if (pending.remove(requestId) == null) return
            answered[requestId] = decision
            while (answered.size > MAX_ANSWERS) answered.remove(answered.keys.first())
        }
    }

    public companion object {
        /** The method names that accept faults. */
        public val METHODS: Set<String> = setOf("pushPolicy")

        /** The most requests that wait for an answer at one time. */
        public const val MAX_PENDING: Int = 64

        /** The most answers that [answers] keeps. Older answers are dropped first. */
        public const val MAX_ANSWERS: Int = 256

        private const val REQUEST_BUFFER = 64
    }
}
