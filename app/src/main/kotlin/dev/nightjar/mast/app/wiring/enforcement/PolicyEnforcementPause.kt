package dev.nightjar.mast.app.wiring.enforcement

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.policy.PolicySimSlots
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.platform.PrefCodec
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.restore.EnforcementPause
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The paused state of the protection, for restore everything.
 *
 * [pause] first stores the paused mark, then sets every SIM to level Watch with no lockdown and no
 * desired values, through the policy state repository. The mark is stored first, so a crash between
 * the two steps leaves the protection paused, never half applied.
 *
 * While the protection is paused ([isPaused]), the reconciler hands over no change, so nothing that
 * restore everything put back to stock is applied again: not a Watch preset value, not a shield
 * override, not a trigger overlay and not the desired state after a call.
 *
 * The pause ends when the user changes the policy again: a level (also Watch), a shield override or a
 * Lockdown. The policy engine calls [endPauseForUserChange] for each of them. As a second way,
 * [isPaused] clears the mark when a SIM is not at level Watch, or has a lockdown.
 */
@Singleton
class PolicyEnforcementPause @Inject constructor(
    private val preferences: PreferenceStore,
    private val repository: PolicyStateRepository,
    @PolicySimSlots private val slots: List<SimSlot>,
    private val clock: PolicyClock,
) : EnforcementPause {
    private val mutex = Mutex()

    /** Pauses the protection. False when the mark or a SIM's state could not be stored. */
    override suspend fun pause(): Boolean = mutex.withLock {
        try {
            preferences.set(PAUSED, true)
            val now = clock.wallMs()
            for (sim in slots) {
                val state = repository.load(sim).copy(level = Level.WATCH, lockdown = null, updatedMs = now)
                repository.commit(state, emptyList())
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The protection could not be paused.", e)
            false
        }
    }

    /**
     * Ends the pause because the user changed a level, an override or a Lockdown. It does nothing
     * when the protection is not paused. A mark that cannot be cleared is logged: the next user
     * change tries again.
     */
    suspend fun endPauseForUserChange() {
        mutex.withLock {
            try {
                if (preferences.get(PAUSED).first()) preferences.set(PAUSED, false)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The pause could not be ended.", e)
            }
        }
    }

    /**
     * True while the protection is paused. When the user chose a level again, it clears the mark
     * and returns false. A read that fails throws; the reconciler then treats the protection as
     * paused.
     */
    suspend fun isPaused(): Boolean = mutex.withLock {
        if (!preferences.get(PAUSED).first()) return@withLock false
        val states = repository.loadAll(slots)
        if (states.all { it.level == Level.WATCH && it.lockdown == null }) return@withLock true
        preferences.set(PAUSED, false)
        false
    }

    companion object {
        private const val TAG: String = "NjEnforcementPause"

        /** The paused mark. */
        val PAUSED: PrefKey<Boolean> = PrefKey("enforcement.paused", false, PrefCodec.BOOLEAN)
    }
}

/** Binds the pause of restore everything to the policy. */
@Module
@InstallIn(SingletonComponent::class)
abstract class EnforcementPauseWiringModule {
    @Binds
    abstract fun enforcementPause(pause: PolicyEnforcementPause): EnforcementPause
}
