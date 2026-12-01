package dev.nightjar.mast.core.api.fakes.plugin

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import nightjar.contract.v1.NormalizedEvent
import java.nio.ByteBuffer

/**
 * An [Analyzer] that emits configured findings for matching event types.
 *
 * - [onEvent] returns the findings configured for the body type of the event, in the configured
 *   order. An event of another type, or an event without a body, gives no findings.
 * - [onTick] returns [tickFindings].
 * - The state is the number of steps so far, as 8 bytes in big-endian order. Each step adds one
 *   (clamped at [Long.MAX_VALUE]). A state that is not 8 bytes long counts as 0, so a broken
 *   checkpoint never makes the fake throw. A test can read the count with [stepCount].
 * - The fake is deterministic: the same inputs give the same step. It reads no clock.
 *
 * A test can make the next steps throw with [failNext], to check how the runtime handles an
 * analyzer that throws. [callLog] records every call; the state argument is a copy.
 *
 * @param descriptor The descriptor that [Analyzer.descriptor] returns.
 * @param findingsByType The findings to emit for each event body type.
 * @param tickFindings The findings to emit on each tick.
 */
public class FakeAnalyzer(
    override val descriptor: AnalyzerDescriptor,
    findingsByType: Map<EventType, List<Finding>> = emptyMap(),
    tickFindings: List<Finding> = emptyList(),
    override val meta: PluginMeta = pluginFakeMeta(descriptor.id),
) : Analyzer {
    private val byType: Map<EventType, List<Finding>> = findingsByType.mapValues { (_, list) -> list.toList() }
    private val lock = Any()
    private val pendingFailures = ArrayDeque<RuntimeException>()

    /** The findings that each tick emits. */
    public val tickFindings: List<Finding> = tickFindings.toList()

    /** The calls on this fake. */
    public val callLog: PluginCallLog = PluginCallLog()

    /**
     * Makes the next [times] calls of [onEvent] or [onTick] throw [error]. The step then does not
     * count.
     *
     * @throws IllegalArgumentException when [times] is less than 1.
     */
    public fun failNext(error: RuntimeException = IllegalStateException(FAILURE_TEXT), times: Int = 1) {
        require(times >= 1) { "times must be 1 or more: $times" }
        synchronized(lock) { repeat(times) { pendingFailures.addLast(error) } }
    }

    override fun initialState(): ByteArray {
        callLog.record("initialState")
        return encode(0L)
    }

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        callLog.record("onEvent", event, ctx, state, nowNs)
        throwPendingFailure()
        val type = EventType.of(event)
        val findings = if (type == null) emptyList() else byType[type].orEmpty()
        return AnalyzerStep(encode(stepCount(state).saturatingInc()), findings)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        callLog.record("onTick", ctx, state, nowNs)
        throwPendingFailure()
        return AnalyzerStep(encode(stepCount(state).saturatingInc()), tickFindings)
    }

    /** The deadline that [nextDeadlineNs] gives. Null: no time-based work. */
    var deadlineNs: Long? = null

    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = deadlineNs

    private fun throwPendingFailure() {
        val failure = synchronized(lock) { pendingFailures.removeFirstOrNull() }
        if (failure != null) throw failure
    }

    /** State helpers of the fake analyzer. */
    public companion object {
        private const val STATE_BYTES: Int = Long.SIZE_BYTES

        /** The message of the default exception of [failNext]. */
        public const val FAILURE_TEXT: String = "failure injected by the fake analyzer"

        /** The number of steps that [state] holds, or 0 when [state] is not 8 bytes long. */
        public fun stepCount(state: ByteArray): Long =
            if (state.size == STATE_BYTES) ByteBuffer.wrap(state).long else 0L

        private fun encode(count: Long): ByteArray = ByteBuffer.allocate(STATE_BYTES).putLong(count).array()
    }
}
