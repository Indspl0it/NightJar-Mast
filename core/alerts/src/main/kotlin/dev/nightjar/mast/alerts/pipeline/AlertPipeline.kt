package dev.nightjar.mast.alerts.pipeline

import dev.nightjar.mast.alerts.decide.AlertDecider
import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.decide.DecisionResult
import dev.nightjar.mast.alerts.decide.Delivery
import dev.nightjar.mast.alerts.decide.NotificationKind
import dev.nightjar.mast.alerts.decide.RateState
import dev.nightjar.mast.alerts.decide.RateStateCodec
import dev.nightjar.mast.alerts.decide.SuppressedReason
import dev.nightjar.mast.alerts.mute.ActiveMutes
import dev.nightjar.mast.alerts.post.PostResult
import dev.nightjar.mast.alerts.settings.AlertSettings
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.service.platform.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/**
 * Counts of what the pipeline did since start, for Health. Each count saturates.
 *
 * @property decisions the incident events and held releases that gave a decision.
 * @property skippedEvents events the decider rejected (for example, a clock before the epoch).
 * @property postFailures shows that failed or threw.
 * @property logFailures `notifications` writes that failed. The alert still showed.
 * @property stateFailures rate state reads or writes that failed.
 */
data class AlertPipelineCounts(
    val decisions: Long = 0,
    val skippedEvents: Long = 0,
    val postFailures: Long = 0,
    val logFailures: Long = 0,
    val stateFailures: Long = 0,
)

/**
 * Connects the incident lifecycle to the alert decider, the poster and the
 * notification log.
 *
 * - Each incident change gives exactly one decision ([AlertDecider.decide]) with the current
 *   settings and mutes. A decision that shows something goes to [post] at once,
 *   with no wait, so the alert follows the event within the latency budget.
 * - Each decision with a log entry writes one `notifications` row. The row has the delivery time
 *   only when the notification showed. When the system blocks notifications, the rows are still
 *   written, and [notificationsBlocked] is true.
 * - A post that replaces an alert held for the digest takes the held row out of the digest: the row
 *   gets the delivery time of the post.
 * - A post that did not show (blocked, failed) leaves the incident without a posted alert, so its
 *   close gives no "back to normal" notification for an alert that never showed.
 * - The rate state is saved after each change ([AlertStateStore]), so the heads-up windows, the
 *   posted alerts and the held alerts stay over a restart.
 * - A settings or incident flow that fails is collected again at the next event, never by timer:
 *   a call to [refresh] (the store opened, the app came to the front).
 * - Events run one at a time in arrival order. No failure of the log, the state store or the poster
 *   stops the pipeline: each is counted in [counts].
 *
 * @param notificationsEnabled true when the app may post notifications. An error reads as false.
 * @param onHeldForDigest called after an alert was written to the log as held for the morning
 *   digest. The digest scheduler arms its alarm from it. It must not block and must not throw.
 */
class AlertPipeline(
    private val updates: Flow<IncidentUpdate>,
    private val settings: Flow<AlertSettings>,
    private val mutes: StateFlow<ActiveMutes>,
    private val post: AlertPost,
    private val log: NotificationLog,
    private val stateStore: AlertStateStore,
    private val notificationsEnabled: () -> Boolean,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val onHeldForDigest: () -> Unit = {},
) {
    private val started = AtomicBoolean(false)
    private val lock = Mutex()
    private val currentSettings = MutableStateFlow(AlertSettings())
    private val blocked = MutableStateFlow(!enabled())
    private val mutableCounts = MutableStateFlow(AlertPipelineCounts())

    /** Holds one wish to collect a failed flow again. It ends the wait after a failure. */
    private val resubscribe = Channel<Unit>(Channel.CONFLATED)

    // Guarded by lock. Null until the saved state was read once.
    private var state: RateState? = null
    private var savedText: String? = null

    /** True when the system does not let the app post notifications. Health and Settings show it. */
    val notificationsBlocked: StateFlow<Boolean> = blocked.asStateFlow()

    /** What the pipeline did since start. */
    val counts: StateFlow<AlertPipelineCounts> = mutableCounts.asStateFlow()

    /**
     * Starts to listen to the settings and the incident changes. Returns the
     * job, or null when the pipeline was started already.
     */
    fun start(): Job? {
        if (!started.compareAndSet(false, true)) return null
        refreshPermission()
        return scope.launch {
            launch {
                settings
                    .untilFailure()
                    .catch { /* The last settings stay in use. */ }
                    .collect { currentSettings.value = it }
            }
            updates.untilFailure().collect { update -> lock.withLock { handle(update) } }
        }
    }

    /**
     * Collects a settings or incident flow that failed again. Call it when the store can be read
     * again, for example after it opened or when the app comes to the front. It does nothing
     * while the flows work.
     */
    fun refresh() {
        resubscribe.trySend(Unit)
    }

    /** Reads the notification permission again, for example when the app comes to the front. */
    fun refreshPermission(): Boolean {
        val isBlocked = !enabled()
        blocked.value = isBlocked
        return isBlocked
    }

    /** Handles one incident change now. [start] calls it for each change; tests call it directly. */
    suspend fun onUpdate(update: IncidentUpdate) = lock.withLock { handle(update) }

    private suspend fun handle(update: IncidentUpdate) {
        decideAndApply(update.incident) { current, nowMs ->
            AlertDecider.decide(
                update = update,
                settings = currentSettings.value,
                state = current,
                mutes = mutes.value.muteSet,
                nowMs = nowMs,
            )
        }
        refreshPermission()
    }

    private suspend fun decideAndApply(incident: Incident, decide: (RateState, Long) -> DecisionResult) {
        val nowMs = now()
        val result = try {
            decide(loadState(), nowMs)
        } catch (e: IllegalArgumentException) {
            mutableCounts.update { it.copy(skippedEvents = sat(it.skippedEvents)) }
            return
        }
        countDecision()
        val decision = result.decision
        var next = result.state
        val shown = when (decision) {
            is Decision.Post, is Decision.Update, is Decision.BackToNormal -> show(decision, incident)
            is Decision.Hold, is Decision.NoAlert -> null
        }
        if (decision is Decision.Post) {
            if (shown != PostResult.POSTED) next = next.withoutDelivery(decision.incidentId)
            if (decision.supersedesHeld) takeOutOfDigest(decision.incidentId, nowMs)
        }
        saveState(next)
        decision.log?.let { entry ->
            val delivered = if (shown == PostResult.POSTED) nowMs else null
            val row = NotificationLogRow.of(entry, decision.incidentId, nowMs, delivered)
            val written = writeRow(row)
            if (written && row.kind == NotificationKind.SUPPRESSED.key &&
                row.suppressedReason == SuppressedReason.FREQUENCY.key && row.deliveredMs == null
            ) {
                try {
                    onHeldForDigest()
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    // The digest alarm is a convenience: the held row stays in the log for the next start.
                }
            }
        }
    }

    private suspend fun show(decision: Decision, incident: Incident): PostResult {
        val result = try {
            post.post(decision, incident)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PostResult.FAILED
        }
        if (result == PostResult.FAILED) mutableCounts.update { it.copy(postFailures = sat(it.postFailures)) }
        return result
    }

    /** Gives the held digest rows of [id] the delivery time of the post that replaces them. */
    private suspend fun takeOutOfDigest(id: IncidentId, nowMs: Long) {
        try {
            log.forIncident(id.value)
                .filter { isHeldForDigest(it) }
                .forEach { log.markDelivered(it.id, nowMs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            countLogFailure()
        }
    }

    private suspend fun writeRow(row: NotificationLogRow): Boolean {
        return try {
            log.insert(row)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            countLogFailure()
            false
        }
    }

    private suspend fun loadState(): RateState {
        state?.let { return it }
        val text = try {
            stateStore.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            countStateFailure()
            null
        }
        val decoded = RateStateCodec.decode(text)
        state = decoded.state
        savedText = if (decoded.unreadable) null else text
        return decoded.state
    }

    private suspend fun saveState(next: RateState) {
        state = next
        val text = RateStateCodec.encode(next)
        if (text == savedText) return
        try {
            stateStore.save(text)
            savedText = text
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            countStateFailure()
        }
    }

    /**
     * This flow. When it fails, the result waits for the next [resubscribe] event, then collects
     * this flow again. A flow that ends without failure ends the result. No timer runs.
     */
    private fun <T> Flow<T>.untilFailure(): Flow<T> {
        val upstream = this
        return flow {
            while (true) {
                var failed = false
                upstream.catch { cause ->
                    if (cause is CancellationException) throw cause
                    failed = true
                }.collect { emit(it) }
                if (!failed) return@flow
                resubscribe.receive()
            }
        }
    }

    private fun enabled(): Boolean = try {
        notificationsEnabled()
    } catch (e: RuntimeException) {
        false
    }

    private fun now(): Long = clock.wallMs().coerceAtLeast(0L)

    private fun countDecision() = mutableCounts.update { it.copy(decisions = sat(it.decisions)) }

    private fun countLogFailure() = mutableCounts.update { it.copy(logFailures = sat(it.logFailures)) }

    private fun countStateFailure() = mutableCounts.update { it.copy(stateFailures = sat(it.stateFailures)) }

    companion object {
        /** The longest wait for one incident read, for the digest store. It is a request timeout. */
        const val DEFAULT_READ_TIMEOUT_MS: Long = 2_000L

        /** True for a row that waits for the morning digest. */
        internal fun isHeldForDigest(logged: LoggedNotification): Boolean =
            logged.row.kind == NotificationKind.SUPPRESSED.key &&
                logged.row.suppressedReason == SuppressedReason.FREQUENCY.key &&
                logged.digestId == null &&
                logged.row.deliveredMs == null

        private fun sat(value: Long): Long = if (value == Long.MAX_VALUE) value else value + 1

        /** The state with the record of [id] marked as not posted. */
        private fun RateState.withoutDelivery(id: IncidentId): RateState {
            val record = incidents[id] ?: return this
            return copy(incidents = incidents + (id to record.copy(delivery = Delivery.NONE, channel = null)))
        }
    }
}
