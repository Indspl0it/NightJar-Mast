package dev.nightjar.mast.enforcement.mechanisms.qminas

import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.model.BandPreference
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.RadioPolicyProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The shared adapter of the modem band preference (the system selection preference of the NAS
 * service), so that actions that limit bands never write it on their own.
 *
 * - [capture] reads the current preference of a SIM; the caller keeps it for the revert.
 * - [apply] checks that the SIM still has the kept preference, sets the new one through the radio
 *   policy provider (journal transaction, emergency rule of the provider) and reads it back. A
 *   read-back that differs is uncertain, so the engine verifies and reverts.
 * - [revert] sets the kept preference again when the SIM still has the applied one.
 *
 * The allowed network types are not set here: the network type controller is their only writer.
 * A band change causes signalling, so the actions that use this adapter declare a signalling cost
 * and pass the signalling rate limit of the engine.
 *
 * @param policy The radio policy provider, or null when the backend has none.
 */
class BandPreferenceMechanism(private val policy: RadioPolicyProvider?) {
    private val mutex = Mutex()

    /** The current band preference of [sim], or null when it cannot be read. */
    suspend fun capture(sim: SimSlot): BandPreference? = policy?.let { read(it, sim) }

    /** Sets [next] on [sim], expecting the kept preference [prev]. */
    suspend fun apply(
        sim: SimSlot,
        prev: BandPreference,
        next: BandPreference,
        txn: TxnId,
    ): ApplyResult = mutex.withLock {
        val radio = policy ?: return@withLock ApplyResult.Unsupported
        val current = read(radio, sim) ?: return@withLock ApplyResult.Failed(READ_FAILED)
        if (current == next) return@withLock ApplyResult.Applied(null)
        if (current != prev) {
            return@withLock ApplyResult.Refused(RefuseReason.PREV_MISMATCH, CHANGED_SINCE_READ)
        }
        when (val sent = send(radio, sim, next, txn)) {
            null -> ApplyResult.Uncertain(SEND_THREW)
            is ControlResult.Done -> when (read(radio, sim)) {
                next -> ApplyResult.Applied(null)
                null -> ApplyResult.Uncertain(READ_BACK_FAILED)
                else -> ApplyResult.Uncertain(READ_BACK_MISMATCH)
            }
            else -> ApplyResult.of(sent)
        }
    }

    /** Sets the kept preference [saved] on [sim] again, when it still has the [applied] one. */
    suspend fun revert(sim: SimSlot, saved: BandPreference, applied: BandPreference, txn: TxnId): RevertResult =
        mutex.withLock {
            val radio = policy ?: return@withLock RevertResult.Unsupported
            val current = read(radio, sim) ?: return@withLock RevertResult.Failed(READ_FAILED)
            if (current == saved) return@withLock RevertResult.NothingToRevert(ALREADY_PREVIOUS)
            if (current != applied) {
                return@withLock RevertResult.Refused(RefuseReason.PREV_MISMATCH, CHANGED_SINCE_APPLY)
            }
            when (val sent = send(radio, sim, saved, txn)) {
                null -> RevertResult.Uncertain(SEND_THREW)
                is ControlResult.Done -> when (read(radio, sim)) {
                    saved -> RevertResult.Reverted(null)
                    null -> RevertResult.Uncertain(READ_BACK_FAILED)
                    else -> RevertResult.Uncertain(READ_BACK_MISMATCH)
                }
                else -> RevertResult.of(sent)
            }
        }

    private suspend fun read(radio: RadioPolicyProvider, sim: SimSlot): BandPreference? = try {
        radio.bandPreference(sim)
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The band preference read failed (${e::class.java.simpleName}).")
        null
    }

    private suspend fun send(
        radio: RadioPolicyProvider,
        sim: SimSlot,
        pref: BandPreference,
        txn: TxnId,
    ): ControlResult? = try {
        radio.setBandPreference(sim, pref, txn)
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The band preference change threw (${e::class.java.simpleName}).")
        null
    }

    companion object {
        private const val TAG = "NjBandPreference"
        private const val READ_FAILED = "band_preference_read_failed"
        private const val READ_BACK_FAILED = "read_back_failed"
        private const val SEND_THREW = "send_threw"
        private const val CHANGED_SINCE_READ = "the band preference changed since it was read"
        private const val CHANGED_SINCE_APPLY = "the band preference changed after the action set it"
        private const val ALREADY_PREVIOUS = "The band preference already has the previous value."

        /** The detail of a read-back that differs from the set preference. */
        const val READ_BACK_MISMATCH: String = "read_back_mismatch"
    }
}
