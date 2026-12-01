package dev.nightjar.mast.policy.lockdown.onattack

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.lockdown.session.LockdownOutcome
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.reconcile.schedule.SimRoster
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The "Lock down on attack" shield of each SIM. It is off by default.
 */
fun interface AttackLockdownSwitch {
    /** True when "Lock down on attack" is on for [sim]. Unknown counts as off. */
    fun isOn(sim: SimSlot): Boolean

    companion object {
        /** The feature key of the shield. */
        const val FEATURE_ID: String = "lockdown_on_attack"

        /**
         * The switch that reads the user's shield override. Only an explicit "on" turns it on. The
         * value for the whole phone applies to each SIM, and a SIM's own value wins over it, as in
         * the policy merge.
         */
        fun fromOverrides(store: ShieldOverrideStore): AttackLockdownSwitch = AttackLockdownSwitch { sim ->
            val own = store.forSim(sim)[FEATURE_ID]
            (own ?: store.forSim(SimSlot.DEVICE)[FEATURE_ID]) == FeatureValue.On
        }
    }
}

/** What "Lock down on attack" did for one SIM, or for the whole report. */
enum class AttackLockdownOutcome {
    /** A Lockdown with the end condition "1 hour" started. */
    STARTED,

    /** A Lockdown was active already. Nothing was extended and no slot was taken. */
    ALREADY_ACTIVE,

    /** The shield is off for the SIM. */
    SWITCH_OFF,

    /** The report is not an open Threat. */
    NOT_AN_ATTACK,

    /** This incident started its Lockdown before. A new report of it starts nothing. */
    ALREADY_HANDLED,

    /** The Lockdown could not be saved. Nothing changed. A later report of the incident can try again. */
    NOT_SAVED,

    /** The incident names no SIM that the roster knows. */
    NO_SIM,
}

/**
 * The result for one SIM.
 *
 * @property sim The SIM, or null for a result about the whole report.
 */
data class AttackLockdownResult(
    val sim: SimSlot?,
    val outcome: AttackLockdownOutcome,
)

/**
 * "Lock down on attack": a Threat starts a Lockdown of 1 hour on each SIM of the incident
 * whose shield is on.
 *
 * - Only an open incident with the verdict Threat counts. A device-wide incident counts for
 *   every SIM of the roster.
 * - A SIM that has an active Lockdown (manual or from an earlier attack) gets nothing: the second
 *   attack extends nothing, adds no transition.
 * - One incident starts its Lockdown once. A new report of the same incident (a fold) after the
 *   hour ended starts nothing.
 * - The start runs at once. It never waits for a call.
 * - Calls: the change passes the one check of the apply path, which skips changes while a call
 *   is active. This class keeps no call logic of its own.
 *
 * Reports run one at a time. The handled incidents are in memory only and bounded to
 * [MAX_HANDLED]. After a process kill, an open incident can start a Lockdown once more, which the
 * active Lockdown check stops while that Lockdown is still active.
 *
 * @param controller The Lockdown sessions.
 * @param switch The shield of each SIM.
 * @param roster The SIM slots, for a device-wide incident.
 */
class LockdownOnAttack(
    private val controller: LockdownController,
    private val switch: AttackLockdownSwitch,
    private val roster: SimRoster,
) {
    private val mutex = Mutex()

    // Guarded by mutex. The incidents that started their Lockdown, oldest first.
    private val handled = LinkedHashSet<IncidentId>()

    /**
     * Reacts to one incident report. It never waits for a call. Returns one result per
     * SIM of the incident, or one result with a null SIM when the report does not count.
     */
    suspend fun onIncident(incident: Incident): List<AttackLockdownResult> {
        if (incident.verdict != Verdict.LIKELY_ATTACK || !incident.open) {
            return listOf(AttackLockdownResult(null, AttackLockdownOutcome.NOT_AN_ATTACK))
        }
        return mutex.withLock {
            if (incident.id in handled) {
                return@withLock listOf(AttackLockdownResult(null, AttackLockdownOutcome.ALREADY_HANDLED))
            }
            val sims = targetsOf(incident)
            if (sims.isEmpty()) return@withLock listOf(AttackLockdownResult(null, AttackLockdownOutcome.NO_SIM))
            // Nothing to do for a report that changes no state.
            if (sims.none { needsStart(it) }) return@withLock sims.map { skipResult(it) }
            val results = sims.map { startOne(it) }
            if (results.any { it.outcome == AttackLockdownOutcome.STARTED || it.outcome == AttackLockdownOutcome.ALREADY_ACTIVE }) {
                remember(incident.id)
            }
            results
        }
    }

    private fun needsStart(sim: SimSlot): Boolean = switch.isOnSafely(sim) && controller.sessions.value[sim] == null

    private fun skipResult(sim: SimSlot): AttackLockdownResult = AttackLockdownResult(
        sim,
        if (!switch.isOnSafely(sim)) AttackLockdownOutcome.SWITCH_OFF else AttackLockdownOutcome.ALREADY_ACTIVE,
    )

    /** Starts the Lockdown of [sim]. The caller holds the lock. */
    private suspend fun startOne(sim: SimSlot): AttackLockdownResult {
        // The shield or the sessions can change while an earlier SIM starts.
        if (!needsStart(sim)) return skipResult(sim)
        // Only if none is active: a manual Lockdown that started after the check above keeps its
        // own end condition, and the automatic 1 hour never replaces it.
        val result = try {
            controller.startIfNone(sim, LockdownEnd.ONE_HOUR).firstOrNull { it.sim == sim }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NjLog.w(TAG, "Lock down on attack cannot start the Lockdown.", e)
            null
        }
        return when (result?.outcome) {
            LockdownOutcome.STARTED -> AttackLockdownResult(sim, AttackLockdownOutcome.STARTED)
            LockdownOutcome.ALREADY_ACTIVE, LockdownOutcome.REPLACED -> AttackLockdownResult(sim, AttackLockdownOutcome.ALREADY_ACTIVE)
            else -> AttackLockdownResult(sim, AttackLockdownOutcome.NOT_SAVED)
        }
    }

    private fun targetsOf(incident: Incident): List<SimSlot> {
        val real = incident.sims.filterNot { it.isDevice }
        val sims = if (real.isEmpty()) roster.sims().filterNot { it.isDevice } else real
        return sims.distinct().sortedBy { it.index }
    }

    private fun remember(id: IncidentId) {
        handled.remove(id)
        handled.add(id)
        while (handled.size > MAX_HANDLED) handled.remove(handled.first())
    }

    private fun AttackLockdownSwitch.isOnSafely(sim: SimSlot): Boolean = try {
        isOn(sim)
    } catch (e: RuntimeException) {
        // A switch that cannot be read is off: an automatic change never starts on an unknown setting.
        NjLog.w(TAG, "The Lock down on attack setting cannot be read.", e)
        false
    }

    companion object {
        /** The incidents remembered as handled. */
        const val MAX_HANDLED: Int = 256

        private const val TAG = "LockdownOnAttack"
    }
}
