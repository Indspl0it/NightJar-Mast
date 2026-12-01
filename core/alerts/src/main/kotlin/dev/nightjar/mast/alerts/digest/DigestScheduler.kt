package dev.nightjar.mast.alerts.digest

import dev.nightjar.mast.alerts.scale.FrequencyScale
import dev.nightjar.mast.alerts.settings.AlertSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId

/**
 * Posts one morning digest of the alerts held by the Fewer frequency.
 *
 * - The alarm is armed only while an alert is held. It is armed when the first alert is held
 *   ([onItemHeld]) or at start when alerts are held already, and it is removed when a run leaves
 *   nothing held. With nothing held, no alarm is set and the phone is never woken for the digest.
 * - An inexact alarm with a 15 minute window runs at the digest time of the alert settings (08:00
 *   by default). A change of the digest time moves an armed alarm.
 * - At the alarm the held items are collected, one per incident. With no item, nothing is posted.
 * - A posted digest marks its items with its digest ID. A blocked digest marks them as not
 *   delivered, so they do not pile up. A failed post keeps them for the next digest.
 * - After a run that leaves items held, the alarm is set for the next day. A failure in a run never
 *   stops the next one.
 *
 * Digest runs are serial: two runs never take the same items.
 *
 * @param scope the scope of the alarm runs and of the settings watch.
 * @param nowMs the wall clock.
 * @param zone the local time zone, read at each scheduling.
 */
class DigestScheduler(
    private val store: DigestStore,
    private val sink: DigestSink,
    private val alarm: DigestAlarm,
    private val settings: Flow<AlertSettings>,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private val runLock = Mutex()

    @Volatile
    private var minuteOfDay: Int = AlertSettings.DEFAULT_DIGEST_MINUTE_OF_DAY

    @Volatile
    private var started = false

    @Volatile
    private var armed = false

    /**
     * Watches the digest time and arms the alarm when alerts are held. Returns the watch job. The
     * alarm stays off while nothing is held.
     */
    fun start(): Job {
        started = true
        return scope.launch {
            launch { if (anyHeld()) onItemHeld() }
            settings.distinctUntilChangedBy { it.digestMinuteOfDay }.collect { current ->
                minuteOfDay = current.digestMinuteOfDay
                if (armed) schedule(nowMs())
            }
        }
    }

    /** An alert was held for the digest. It arms the alarm when it is not armed. */
    fun onItemHeld() {
        if (!started || armed) return
        schedule(nowMs())
    }

    /**
     * Sets an armed alarm again, for example after a change of the clock or the time zone. Returns
     * the time, or null when no alarm is armed.
     */
    fun reschedule(): Long? = if (armed) schedule(nowMs()) else null

    /** Removes the alarm. */
    fun stop() {
        started = false
        armed = false
        alarm.cancel()
    }

    /** Sets the alarm to the first digest time at or after [fromMs]. Returns that time. */
    private fun schedule(fromMs: Long): Long {
        val at = FrequencyScale.nextDigestMs(fromMs, minuteOfDay, zone())
        armed = true
        alarm.set(at, WINDOW_MS) { scope.launch { onAlarm() } }
        return at
    }

    /** True when an alert is held, or when that cannot be read: the next digest time then looks again. */
    private suspend fun anyHeld(): Boolean = try {
        store.held().isNotEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        true
    }

    /**
     * One alarm: posts the digest. The alarm is set for the next day while alerts are still held
     * (also after a failure), and removed when nothing is held.
     */
    internal suspend fun onAlarm(): DigestOutcome {
        val outcome = try {
            deliver()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            DigestOutcome.FAILED
        }
        if (started) {
            if (anyHeld()) {
                // One millisecond on, so an alarm at the exact digest time does not set itself again for today.
                schedule(nowMs() + 1)
            } else {
                armed = false
                alarm.cancel()
            }
        }
        return outcome
    }

    /** Collects the held items and posts one digest. See [DigestOutcome]. */
    suspend fun deliver(): DigestOutcome = runLock.withLock {
        val held = store.held()
        if (held.isEmpty()) return@withLock DigestOutcome.NOTHING_HELD
        val now = nowMs()
        val items = latestPerIncident(held)
        val day = Instant.ofEpochMilli(items.first().heldMs).atZone(zone()).toLocalDate()
        when (sink.post(Digest(items, day, now))) {
            DigestPostResult.POSTED -> {
                store.markDigested(held, now, delivered = true)
                DigestOutcome.POSTED
            }
            DigestPostResult.BLOCKED -> {
                store.markDigested(held, now, delivered = false)
                DigestOutcome.BLOCKED
            }
            DigestPostResult.FAILED -> DigestOutcome.FAILED
        }
    }

    companion object {
        /** The length of the inexact alarm window. */
        const val WINDOW_MS: Long = 15L * 60L * 1000L

        /**
         * One item per incident: the latest held row (a closed row wins over an open one held at the
         * same time), ordered by the time it was held, oldest first.
         */
        internal fun latestPerIncident(held: List<HeldItem>): List<HeldItem> = held
            .groupBy { it.incidentId }
            .values
            .map { rows -> rows.maxWith(compareBy<HeldItem>({ it.heldMs }, { it.closed }, { it.rowId })) }
            .sortedWith(compareBy({ it.heldMs }, { it.rowId }))
    }
}
