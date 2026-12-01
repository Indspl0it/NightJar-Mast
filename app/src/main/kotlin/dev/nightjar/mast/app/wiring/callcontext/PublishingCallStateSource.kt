package dev.nightjar.mast.app.wiring.callcontext

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import okio.ByteString.Companion.toByteString
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * A [CallStateSource] that also publishes each framework call change on the bus as a
 * `CallStateChanged` event, so the call detectors see the calls of the phone.
 *
 * The framework call state of a subscription has three values. One call episode of a subscription
 * maps to the contract like this:
 * - idle to ringing: a new incoming call, [CallStateChanged.State.STATE_INCOMING].
 * - idle to off hook: a new outgoing call, [CallStateChanged.State.STATE_DIALING].
 * - ringing to off hook: the incoming call is answered, [CallStateChanged.State.STATE_ACTIVE].
 * - off hook to ringing: a second call waits. The first call stays open, so nothing is sent.
 * - any state to idle, or the subscription goes away: [CallStateChanged.State.STATE_DISCONNECTED].
 * Each episode gets a new random 16-byte call hash. The phone number is never read.
 *
 * The default manager (key -1) sees the same calls as the subscriptions, so it publishes nothing:
 * this keeps one bus call per real call. When the registration closes, every open call is sent as
 * disconnected, so no reader keeps a call that the framework can no longer end.
 *
 * Events go out in order through one bounded queue that a coroutine in [scope] drains. A full
 * queue drops the event and counts it in [dropped]. A bus that refuses an event is logged.
 *
 * The drain asks [emergencyFlag] once for each event that is not a disconnect and sets
 * [CallStateChanged.emergency] from the answer. An answer of true stays on the call until it ends,
 * and its disconnect event carries it too. The framework listener of the call context does not
 * wait for this answer, so a slow helper never delays the call state itself. No timer runs.
 *
 * @param inner the framework registration.
 * @param bus the event bus.
 * @param emergencyFlag says whether the phone is in an emergency call.
 * @param scope runs the publisher.
 * @param slotOf the SIM slot index of a subscription ID, or a negative value when not known.
 * @param elapsedNs the elapsed-realtime clock in nanoseconds.
 * @param wallMs the wall clock in milliseconds.
 */
class PublishingCallStateSource(
    private val inner: CallStateSource,
    private val bus: EventBus,
    private val scope: CoroutineScope,
    private val emergencyFlag: EmergencyCallFlag,
    private val slotOf: (Int) -> Int,
    private val elapsedNs: () -> Long,
    private val wallMs: () -> Long,
    private val random: SecureRandom = SecureRandom(),
) : CallStateSource {
    private val lock = Any()
    private val calls = HashMap<Int, OpenCall>()
    private val queue = Channel<NormalizedEvent>(QUEUE_CAPACITY)
    private val started = AtomicBoolean(false)
    private val droppedCount = AtomicLong(0L)
    private var lastSeq = 0L
    private var generation = 0L

    /** One open call of a subscription. */
    private class OpenCall(val hash: ByteArray, val direction: CallStateChanged.Direction, var state: CallStateChanged.State)

    /** The events dropped because the queue was full. */
    val dropped: Long
        get() = droppedCount.get()

    override fun register(listener: (key: Int, state: CallState?) -> Unit): Registration {
        startPublisher()
        // A reading of an older registration that comes late must not open a call again.
        val current = synchronized(lock) { ++generation }
        val registration = try {
            inner.register { key, state ->
                listener(key, state)
                onReading(current, key, state)
            }
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            closeAll(current)
            throw e
        }
        return Registration {
            try {
                registration.close()
            } finally {
                closeAll(current)
            }
        }
    }

    /** Handles one reading of subscription [key] from registration [from]. Null: the subscription is gone. */
    private fun onReading(from: Long, key: Int, state: CallState?) {
        if (key < 0) return
        val event = synchronized(lock) {
            if (from != generation) return
            transition(key, state)
        } ?: return
        offer(event)
    }

    /** Ends registration [from]: sends every open call as disconnected and forgets it. */
    private fun closeAll(from: Long) {
        val events = synchronized(lock) {
            if (from != generation) return
            generation += 1
            val out = calls.entries.map { (key, call) -> event(key, call, CallStateChanged.State.STATE_DISCONNECTED) }
            calls.clear()
            out
        }
        events.forEach(::offer)
    }

    /** The event for the change of [key] to [state], or null when the bus needs none. Under [lock]. */
    private fun transition(key: Int, state: CallState?): NormalizedEvent? {
        val open = calls[key]
        return when (state) {
            null, CallState.IDLE -> open?.let {
                calls.remove(key)
                event(key, it, CallStateChanged.State.STATE_DISCONNECTED)
            }
            CallState.RINGING -> if (open == null) {
                start(key, CallStateChanged.Direction.DIRECTION_MT, CallStateChanged.State.STATE_INCOMING)
            } else {
                // A waiting second call, or the same ring again: the open call stays as it is.
                null
            }
            CallState.OFFHOOK -> when {
                open == null -> start(key, CallStateChanged.Direction.DIRECTION_MO, CallStateChanged.State.STATE_DIALING)
                open.state == CallStateChanged.State.STATE_INCOMING -> {
                    open.state = CallStateChanged.State.STATE_ACTIVE
                    event(key, open, CallStateChanged.State.STATE_ACTIVE)
                }
                else -> null
            }
        }
    }

    private fun start(key: Int, direction: CallStateChanged.Direction, state: CallStateChanged.State): NormalizedEvent? {
        if (calls.size >= MAX_CALLS) {
            // More subscriptions with calls than a phone can have: drop it and count it.
            droppedCount.incrementAndGet()
            return null
        }
        val hash = ByteArray(HASH_BYTES).also(random::nextBytes)
        val call = OpenCall(hash, direction, state)
        calls[key] = call
        return event(key, call, state)
    }

    /** The bus event for [call] of subscription [key] in [state]. Under [lock]. */
    private fun event(key: Int, call: OpenCall, state: CallStateChanged.State): NormalizedEvent {
        val wall = wallMs().coerceAtLeast(0L)
        // Far above the small counters of the other app sources, so the store never folds two
        // events with one sequence number. It never goes back, also when the wall clock does.
        lastSeq = maxOf(lastSeq + 1, saturatingTimes(wall, SEQ_PER_MS))
        val slot = slotOf(key)
        return NormalizedEvent(
            seq = lastSeq,
            ts_elapsed_ns = elapsedNs().coerceAtLeast(0L),
            sim = if (slot >= 0) slot else DEVICE_SIM,
            source = Source.SOURCE_FW,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = BACKEND,
            ts_wall_ms = wall,
            schema_minor = SCHEMA_MINOR,
            call_state_changed = CallStateChanged(
                call_hash = IdHash(value_ = call.hash.toByteString()),
                direction = call.direction,
                state = state,
            ),
        )
    }

    private fun offer(event: NormalizedEvent) {
        if (queue.trySend(event).isFailure) droppedCount.incrementAndGet()
    }

    /** [event] with the emergency mark of its call. Asks [emergencyFlag] once, and not for a disconnect. */
    private suspend fun withEmergency(event: NormalizedEvent, emergencyCalls: MutableSet<okio.ByteString>): NormalizedEvent {
        val call = event.call_state_changed ?: return event
        val hash = call.call_hash?.value_ ?: return event
        val ended = call.state == CallStateChanged.State.STATE_DISCONNECTED
        if (!ended && hash !in emergencyCalls && askFlag()) emergencyCalls += hash
        val emergency = hash in emergencyCalls
        if (ended) emergencyCalls -= hash
        return if (emergency) event.copy(call_state_changed = call.copy(emergency = true)) else event
    }

    private suspend fun askFlag(): Boolean = try {
        emergencyFlag.inEmergencyCall()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        false
    }

    private fun startPublisher() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            // Only this coroutine touches the set, so it needs no lock.
            val emergencyCalls = HashSet<okio.ByteString>()
            for (event in queue) {
                try {
                    bus.publish(listOf(withEmergency(event, emergencyCalls)))
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    NjLog.w(TAG, "A call state event could not be published.", e)
                }
            }
        }
    }

    companion object {
        private const val TAG: String = "CallStatePublisher"

        /** The backend name of events that the app makes. */
        const val BACKEND: String = "app"

        /** The schema minor version of the events. */
        const val SCHEMA_MINOR: Int = 0

        /** The length of a call hash. */
        const val HASH_BYTES: Int = 16

        /** The queue length. A burst of call changes is far shorter. */
        const val QUEUE_CAPACITY: Int = 64

        /** More subscriptions with an open call than a phone can have. */
        const val MAX_CALLS: Int = 16

        private const val DEVICE_SIM: Int = -1
        private const val SEQ_PER_MS: Long = 1_000L

        private fun saturatingTimes(a: Long, b: Long): Long =
            if (a > Long.MAX_VALUE / b) Long.MAX_VALUE else a * b
    }
}
