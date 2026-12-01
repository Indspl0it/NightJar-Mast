package dev.nightjar.mast.app.wiring.lockdown

import dev.nightjar.mast.app.wiring.alarm.DeadlineAlarm
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.lockdown.session.LockdownPreview
import dev.nightjar.mast.policy.lockdown.session.LockdownSessionManager
import dev.nightjar.mast.policy.lockdown.session.LockdownSimResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The app's [LockdownController]: the Lockdown session manager, with each write held under the
 * SIM binding lock.
 *
 * A Lockdown start, stop, place exit or expiry reads the stored level of the SIM and writes it
 * back with the new session. A SIM card change between that read and that write would put the old
 * card's level on the new card. Under [bindingLock] a card change and a Lockdown write never
 * overlap. The preview only reads, so it does not take the lock.
 *
 * [start] runs what the session manager's own start runs, under the same lock:
 * - it reads the stored sessions again after each change of the bound SIM cards, so the sessions
 *   follow the cards (a new or returning card never brings a Lockdown with it), and
 * - it ends each "1 hour" session at its end time.
 *
 * @param manager The Lockdown session manager.
 * @param bindingLock The SIM binding lock.
 * @param wallMs The wall clock.
 * @param alarm The wake-up at the next end time. It is armed again only when the next end time
 *   changes, and it wakes the phone from idle, so a session ends on time while the phone sleeps.
 * @param resume The app resume events (foreground, unlock, a new bridge session). A session that
 *   could not be ended is tried again at the next one.
 */
class SerializedLockdownController(
    private val manager: LockdownSessionManager,
    private val bindingLock: Mutex,
    private val wallMs: () -> Long,
    private val alarm: DeadlineAlarm,
    private val resume: ResumeSignal = ResumeSignal(),
) : LockdownController {

    override val sessions: StateFlow<Map<SimSlot, ActiveLockdown>> = manager.sessions

    override suspend fun preview(sim: SimSlot): LockdownPreview? = manager.preview(sim)

    // Each change is saved and published under the binding lock. The lock is released before the
    // reconcile pass of each SIM runs, so a slow pass never holds up a level change or a card change.
    override suspend fun start(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> =
        manager.finish(timed("start") { manager.stageStart(sim, end) })

    override suspend fun startIfNone(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> =
        manager.finish(timed("start if none") { manager.stageStartIfNone(sim, end) })

    override suspend fun stop(sim: SimSlot?): List<LockdownSimResult> =
        manager.finish(timed("stop") { manager.stageStop(sim) })

    override suspend fun placeExited(placeKey: String): List<LockdownSimResult> =
        manager.finish(timed("place exit") { manager.stagePlaceExited(placeKey) })

    /** Runs [stage] under the binding lock and logs the wait for the lock when it is long. */
    private suspend fun timed(what: String, stage: suspend () -> List<LockdownSessionManager.Staged>): List<LockdownSessionManager.Staged> {
        val asked = System.nanoTime()
        return bindingLock.withLock {
            val waited = (System.nanoTime() - asked) / NANOS_PER_MS
            if (waited > LOCK_WAIT_LOG_MS) NjLog.i(TAG, "waited ${waited}ms for binding lock: lockdown $what")
            stage()
        }
    }

    /**
     * Reads the stored sessions at each value of [bindings] (the first value too), and ends each
     * "1 hour" session at its end time, in [scope].
     *
     * [stored] emits at each change of the stored policy. Each value clears the session of a SIM
     * whose stored state has no Lockdown (for example after restore everything), and so the
     * end alarm of that session. No timer runs.
     */
    fun start(scope: CoroutineScope, bindings: Flow<Any?>, stored: Flow<Any?> = emptyFlow()): Job = scope.launch {
        launch { bindings.collect { bindingLock.withLock { manager.restore() } } }
        launch { stored.collect { manager.clearWhereStoreHasNone() } }
        launch { expiryLoop() }
    }

    /** Ends the due "1 hour" sessions now. Returns true when one ended. */
    suspend fun expireDue(): Boolean =
        manager.finishExpired(timed("expiry") { manager.stageExpireDue(wallMs()) })

    /**
     * The work of the end alarm, also in a process that the alarm just started: reads the stored
     * sessions again (a new process has none in memory yet), then ends the due ones. Returns true
     * when one ended. The expiry loop may end the same session at the same time; the binding lock
     * puts the two in order and the second finds nothing due.
     */
    suspend fun endDueAtAlarm(): Boolean {
        bindingLock.withLock { manager.restore() }
        return expireDue()
    }

    private suspend fun expiryLoop() {
        var armed: Long? = null
        while (true) {
            val snapshot = sessions.value
            val seen = resume.generation.value
            val seenAlarm = alarm.fired.value
            val next = snapshot.values.mapNotNull { it.untilMs }.minOrNull()
            // The alarm is armed again only when the next end time changed.
            if (next != armed) {
                alarm.set(next)
                armed = next
            }
            if (next == null) {
                sessions.first { it != snapshot }
                continue
            }
            if (next - wallMs() > 0) {
                // Sleep until the alarm, or until the sessions change. No timer runs.
                merge(changed(snapshot), alarm.fired.filter { it > seenAlarm }.map { }).first()
                continue
            }
            // A session that could not be ended (a store failure) is tried again when the sessions
            // change or the app resumes, not on a timer.
            if (!expireDue()) merge(changed(snapshot), resumed(seen)).first()
        }
    }

    private fun changed(snapshot: Map<SimSlot, ActiveLockdown>): Flow<Unit> =
        sessions.filter { it != snapshot }.map { }

    private fun resumed(seen: Long): Flow<Unit> = resume.generation.filter { it > seen }.map { }

    private companion object {
        const val TAG: String = "NjPolicy"
        const val LOCK_WAIT_LOG_MS: Long = 500L
        const val NANOS_PER_MS: Long = 1_000_000L
    }
}
