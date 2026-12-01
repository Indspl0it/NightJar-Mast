package dev.nightjar.mast.research.celllock

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.research.unlock.WriteReadiness
import dev.nightjar.mast.research.write.AttemptResult
import dev.nightjar.mast.research.write.ResearchWriteAudit
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/** The last lock or removal that the control sent, with its answer. */
data class CellLockResult(val action: CellLockAction, val target: String, val outcome: ResearchWriteOutcome)

/**
 * The state of the cell and band lock control.
 *
 * @property bound false when this build has no lock path. The control then says that the lock is not available.
 * @property lockAvailable true while the OEM radio service answers on this phone.
 * @property form the text of the fields.
 * @property bad the fields to mark as not valid. A required field that is still empty is not in it.
 * @property canSubmit true when every field is valid.
 * @property submitting true while a lock or removal runs. A second one waits until it ends.
 * @property last the answer to the last lock or removal, or null before the first one.
 * @property auditMissing true when an audit row of the last attempt could not be stored.
 */
data class CellBandLockUiState(
    val bound: Boolean = false,
    val lockAvailable: Boolean = false,
    val form: CellLockForm = CellLockForm(),
    val bad: Set<LockField> = emptySet(),
    val canSubmit: Boolean = false,
    val submitting: Boolean = false,
    val last: CellLockResult? = null,
    val auditMissing: Boolean = false,
)

/**
 * The cell and band lock control of Research. A lock or removal goes out at once when the user
 * taps the button. The control keeps no lock state: the OEM radio service has no call to read a
 * lock back, so the screen shows only the answer to the last send.
 */
@HiltViewModel
class CellBandLockViewModel internal constructor(
    private val flow: CellLockFlow,
    private val port: CellBandLockPort?,
) : ViewModel() {

    @Inject
    constructor(
        readiness: WriteReadiness,
        port: Optional<CellBandLockPort>,
        audit: Optional<ResearchWriteAudit>,
        clock: Optional<Clock>,
    ) : this(
        CellLockFlow(
            gate = readiness,
            port = port.orElse(null),
            audit = audit.orElse(null),
            wallMs = if (clock.isPresent) clock.get()::wallMs else System::currentTimeMillis,
        ),
        port = port.orElse(null),
    )

    private val state = MutableStateFlow(CellBandLockUiState(bound = port != null))

    val uiState: StateFlow<CellBandLockUiState> =
        state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), state.value)

    init {
        val bound = port
        if (bound != null) {
            viewModelScope.launch {
                try {
                    bound.lockAvailable.collect { available -> state.update { it.copy(lockAvailable = available) } }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The availability source failed. The lock stays "not available" until the screen opens again.
                    state.update { it.copy(lockAvailable = false) }
                }
            }
        }
    }

    fun setSim(sim: Int) {
        if (sim !in CellLockRequest.SIM_SLOTS) return
        edit { it.copy(sim = sim) }
    }

    /** A new network type. The numbers stay, so the user can check them against the new bounds. */
    fun setNetType(netType: LockNetType) = edit { it.copy(netType = netType) }

    fun setField(field: LockField, text: String) {
        val digits = CellLockInput.digitsOnly(text)
        edit {
            when (field) {
                LockField.ARFCN -> it.copy(arfcn = digits)
                LockField.PCI -> it.copy(pci = digits)
                LockField.BAND -> it.copy(band = digits)
                LockField.SCS -> it.copy(scs = digits)
                LockField.LOCK_MODE -> it.copy(lockMode = digits)
            }
        }
    }

    fun setEnforce(value: Boolean) = edit { it.copy(enforce = value) }

    fun setGsm1900(value: Boolean) = edit { it.copy(enableGsm1900 = value) }

    /** Sends the lock. Does nothing while another send runs or while a field is not valid. */
    fun lock() {
        val parsed = CellLockInput.parse(state.value.form) as? CellLockParse.Valid ?: return
        send(CellLockAction.LOCK, parsed.request.target) { flow.lock(parsed.request) }
    }

    /** Removes the lock of the chosen SIM and network type. Does nothing while another send runs. */
    fun unlock() {
        val form = state.value.form
        send(CellLockAction.UNLOCK, unlockTarget(form.sim, form.netType)) { flow.unlock(form.sim, form.netType) }
    }

    /** Closes the answer of the last send. */
    fun dismissResult() {
        state.update { if (it.submitting) it else it.copy(last = null, auditMissing = false) }
    }

    private fun send(
        action: CellLockAction,
        target: String,
        run: suspend () -> AttemptResult,
    ) {
        var started = false
        state.update {
            // update can run this block again after a lost race, so the flag is set from the last run.
            started = false
            if (it.submitting) {
                it
            } else {
                started = true
                it.copy(submitting = true, last = null, auditMissing = false)
            }
        }
        if (!started) return
        viewModelScope.launch {
            try {
                val result = run()
                state.update {
                    it.copy(last = CellLockResult(action, target, result.outcome), auditMissing = !result.audited)
                }
            } finally {
                state.update { it.copy(submitting = false) }
            }
        }
    }

    private fun edit(change: (CellLockForm) -> CellLockForm) {
        state.update { current ->
            val form = change(current.form)
            val parsed = CellLockInput.parse(form)
            current.copy(
                form = form,
                bad = (parsed as? CellLockParse.Invalid)?.bad.orEmpty(),
                canSubmit = parsed is CellLockParse.Valid,
            )
        }
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
    }
}
