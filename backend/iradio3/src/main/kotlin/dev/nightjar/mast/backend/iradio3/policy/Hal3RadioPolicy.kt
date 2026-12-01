package dev.nightjar.mast.backend.iradio3.policy

import dev.nightjar.mast.dal.api.model.TransparencyState
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The radio-policy controls of the radio interface 3.0: the encryption requirement, the network
 * transparency reports and 5G standalone (N1) registration. The methods have the names and the
 * contract of the matching radio-policy provider methods. Requiring encryption is
 * [setNullCipherAllowed] with `false`.
 *
 * A change runs these steps, one change at a time:
 * 1. A transaction value of 0 is refused with [RefuseReason.NO_TXN]. The caller journals the
 *    change under its transaction.
 * 2. The current value is read. A getter that throws gives the result of that exception (see
 *    below), and nothing is changed.
 * 3. A value that is already in place is not written again. The result is [ControlResult.Done].
 * 4. The setter is called, then the value is read back. Equal: [ControlResult.Done] with the
 *    read-back. Else the result is [ControlResult.Failed] with what was written and what was read
 *    back. Nothing is written back: a failed change is reported, not repaired, and Restore
 *    everything is the one way back.
 *
 * Steps 3 and 4 run to the end also when the caller is cancelled, so a cancel never leaves a
 * change without its read-back.
 *
 * Exceptions map to results like this. The message of an exception is never kept, because
 * framework messages can hold device data.
 * - [UnsupportedOperationException] or [NoSuchMethodException]: [ControlResult.Unsupported].
 * - [SecurityException] (no privileged phone permission) or [IllegalStateException] (no telephony
 *   service, no subscription in the SIM slot): [ControlResult.Refused] with
 *   [RefuseReason.NOT_AVAILABLE].
 * - Any other exception: [ControlResult.Failed] with the class name.
 *
 * The read-back holds one byte per preference, 1 for on and 0 for off.
 *
 * @property surface Reads and changes the phone preferences.
 * @property dispatcher Runs the blocking framework calls.
 */
public class Hal3RadioPolicy(
    private val surface: Hal3PolicySurface,
    private val dispatcher: CoroutineDispatcher,
) {
    private val lock = Mutex()

    /** Whether the phone allows a connection without encryption. Null when it cannot be read. */
    public suspend fun nullCipherAllowed(): Boolean? =
        readOrNull(Hal3Preference.NULL_CIPHER_AND_INTEGRITY, SimSlot.DEVICE)

    /** Allows ([allowed] true) or refuses ([allowed] false) a connection without encryption. */
    public suspend fun setNullCipherAllowed(allowed: Boolean, txn: TxnId): ControlResult =
        change(SimSlot.DEVICE, linkedMapOf(Hal3Preference.NULL_CIPHER_AND_INTEGRITY to allowed), txn)

    /** The state of the transparency reports. A value that cannot be read is null. */
    public suspend fun transparency(): TransparencyState = TransparencyState(
        identifierDisclosure = readOrNull(Hal3Preference.IDENTIFIER_DISCLOSURE, SimSlot.DEVICE),
        securityAlgorithms = readOrNull(Hal3Preference.SECURITY_ALGORITHM_REPORTS, SimSlot.DEVICE),
    )

    /** Turns the identifier disclosure reports and the security algorithm reports on or off. */
    public suspend fun setTransparency(
        identifierDisclosure: Boolean,
        securityAlgorithms: Boolean,
        txn: TxnId,
    ): ControlResult =
        change(
            SimSlot.DEVICE,
            linkedMapOf(
                Hal3Preference.IDENTIFIER_DISCLOSURE to identifierDisclosure,
                Hal3Preference.SECURITY_ALGORITHM_REPORTS to securityAlgorithms,
            ),
            txn,
        )

    /** Whether 5G standalone registration is on for [sim]. Null when it cannot be read. */
    public suspend fun n1Mode(sim: SimSlot): Boolean? = readOrNull(Hal3Preference.N1_MODE, sim)

    /** Turns 5G standalone registration on or off for [sim]. */
    public suspend fun setN1Mode(sim: SimSlot, enabled: Boolean, txn: TxnId): ControlResult =
        change(sim, linkedMapOf(Hal3Preference.N1_MODE to enabled), txn)

    private suspend fun readOrNull(preference: Hal3Preference, sim: SimSlot): Boolean? =
        withContext(dispatcher) {
            when (val read = readOne(preference, sim)) {
                is Read.Value -> read.value
                is Read.Failure -> null
            }
        }

    private suspend fun change(sim: SimSlot, targets: Map<Hal3Preference, Boolean>, txn: TxnId): ControlResult =
        lock.withLock {
            if (txn.value == 0L) {
                return@withLock ControlResult.Refused(RefuseReason.NO_TXN, "the journal transaction is not valid")
            }
            withContext(dispatcher) { changeLocked(sim, targets) }
        }

    private suspend fun changeLocked(
        sim: SimSlot,
        targets: Map<Hal3Preference, Boolean>,
    ): ControlResult {
        val prior = LinkedHashMap<Hal3Preference, Boolean>()
        for (preference in targets.keys) {
            when (val read = readOne(preference, sim)) {
                is Read.Value -> prior[preference] = read.value
                is Read.Failure -> return read.result
            }
        }
        val pending = targets.filter { (preference, value) -> prior[preference] != value }
        if (pending.isEmpty()) return ControlResult.Done(readBack(targets.keys, prior))
        // From here on the change runs to the end, so it always gets its read-back.
        return withContext(NonCancellable) { applyChange(sim, targets, pending) }
    }

    /**
     * Writes [pending], then reads every preference of [targets] back. A failure is reported with
     * what was written and what was read back. Nothing is written back: the journal keeps the old
     * values, and Restore everything is the one way back.
     */
    private fun applyChange(
        sim: SimSlot,
        targets: Map<Hal3Preference, Boolean>,
        pending: Map<Hal3Preference, Boolean>,
    ): ControlResult {
        val written = ArrayList<Hal3Preference>()
        for ((preference, value) in pending) {
            val error = writeOne(preference, sim, value)
            if (error != null) {
                // Nothing changed when the first setter threw before it wrote anything.
                if (written.isEmpty()) return error
                return ControlResult.Failed(failure("a setter failed", error, written, readAll(targets.keys, sim)))
            }
            written += preference
        }
        val after = LinkedHashMap<Hal3Preference, Boolean>()
        for (preference in targets.keys) {
            when (val read = readOne(preference, sim)) {
                is Read.Value -> after[preference] = read.value
                is Read.Failure ->
                    return ControlResult.Failed(failure("the read-back failed", read.result, written, after))
            }
        }
        if (targets.any { (preference, value) -> after[preference] != value }) {
            return ControlResult.Failed(
                "the read-back differs from the new value; ${state(written, after)}",
            )
        }
        return ControlResult.Done(readBack(targets.keys, after))
    }

    /** The values of [order] that can be read now. A preference that cannot be read is left out. */
    private fun readAll(order: Collection<Hal3Preference>, sim: SimSlot): Map<Hal3Preference, Boolean> {
        val out = LinkedHashMap<Hal3Preference, Boolean>()
        for (preference in order) (readOne(preference, sim) as? Read.Value)?.let { out[preference] = it.value }
        return out
    }

    private fun readOne(preference: Hal3Preference, sim: SimSlot): Read = try {
        Read.Value(surface.read(preference, sim))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Read.Failure(resultOf(e))
    }

    /** Calls the setter. Returns null on success, else the result of the exception. */
    private fun writeOne(preference: Hal3Preference, sim: SimSlot, value: Boolean): ControlResult? = try {
        surface.write(preference, sim, value)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        resultOf(e)
    }

    private sealed interface Read {
        data class Value(val value: Boolean) : Read

        data class Failure(val result: ControlResult) : Read
    }

    private companion object {
        fun resultOf(e: Exception): ControlResult = when (e) {
            is UnsupportedOperationException, is NoSuchMethodException -> ControlResult.Unsupported
            is SecurityException ->
                ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "the app has no privileged phone permission")
            is IllegalStateException ->
                ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "no telephony service or no subscription")
            else -> ControlResult.Failed("the framework call threw ${e.javaClass.simpleName}")
        }

        fun failure(
            what: String,
            cause: ControlResult,
            written: List<Hal3Preference>,
            readBack: Map<Hal3Preference, Boolean>,
        ): String {
            val detail = when (cause) {
                is ControlResult.Failed -> cause.error
                is ControlResult.Refused -> cause.detail
                ControlResult.Unsupported -> "unsupported"
                is ControlResult.Done -> "done"
            }
            return "$what ($detail); ${state(written, readBack)}"
        }

        /** What was written and what was read back, by preference name, for a failure text. */
        fun state(written: List<Hal3Preference>, readBack: Map<Hal3Preference, Boolean>): String {
            val wrote = written.joinToString(",") { it.name.lowercase() }
            val read = if (readBack.isEmpty()) {
                "unknown"
            } else {
                readBack.entries.joinToString(",") { (preference, on) ->
                    "${preference.name.lowercase()}=${if (on) 1 else 0}"
                }
            }
            return "written: $wrote; read back: $read"
        }

        fun readBack(order: Collection<Hal3Preference>, values: Map<Hal3Preference, Boolean>): ByteArray =
            ByteArray(order.size) { index -> if (values[order.elementAt(index)] == true) 1 else 0 }
    }
}
