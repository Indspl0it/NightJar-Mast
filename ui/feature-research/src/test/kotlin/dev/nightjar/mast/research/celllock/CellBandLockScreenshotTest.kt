package dev.nightjar.mast.research.celllock

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.research.unlock.UnlockInputs
import dev.nightjar.mast.research.unlock.UnlockRules
import dev.nightjar.mast.research.unlock.WriteReadinessUiState
import dev.nightjar.mast.research.write.RefusalReason
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the cell and band lock screen, one for each state: no lock path in the build, a phone
 * without the OEM radio service, research mode off, the empty form, a valid LTE form, a valid NR
 * form, a field that is not valid, a send in progress and every answer. Each golden is in the shared
 * matrix (dark and light). The state is fixed, with no real data source.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class CellBandLockScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 1500.dp) { content() }

    private val researchOn = WriteReadinessUiState(loading = false, checks = UnlockRules.evaluate(UnlockInputs(researchMode = true)))
    private val researchOff = WriteReadinessUiState(loading = false, checks = UnlockRules.evaluate(UnlockInputs(researchMode = false)))

    private val ready = CellBandLockUiState(bound = true, lockAvailable = true)

    private val lteForm = CellLockForm(sim = 0, netType = LockNetType.LTE, arfcn = "1300", pci = "123", band = "3")
    private val nrForm = CellLockForm(
        sim = 1,
        netType = LockNetType.NR,
        arfcn = "632628",
        pci = "401",
        band = "78",
        scs = "1",
        lockMode = "1",
        enforce = true,
    )

    private fun filled(form: CellLockForm) = ready.copy(form = form, canSubmit = true)

    private fun result(action: CellLockAction, target: String, outcome: ResearchWriteOutcome) =
        filled(lteForm).copy(last = CellLockResult(action, target, outcome))

    private val lockTarget = "sim1/lte/arfcn1300/pci123"
    private val unlockTarget = "sim1/lte"

    @Composable
    private fun screen(state: CellBandLockUiState, readiness: WriteReadinessUiState = researchOn) {
        CellBandLockScreen(
            state = state,
            readiness = readiness,
            onBack = {},
            actions = CellLockActions(
                onSim = {},
                onNetType = {},
                onField = { _, _ -> },
                onEnforce = {},
                onGsm1900 = {},
                onLock = {},
                onUnlock = {},
                onDismiss = {},
            ),
        )
    }

    @Test
    fun noLockPathInTheBuild() = golden("research_lock_no_path") { screen(CellBandLockUiState(bound = false)) }

    @Test
    fun serviceNotAvailable() = golden("research_lock_service_not_available") {
        screen(CellBandLockUiState(bound = true, lockAvailable = false))
    }

    @Test
    fun researchModeOff() = golden("research_lock_research_off") { screen(filled(lteForm), researchOff) }

    @Test
    fun readinessLoading() = golden("research_lock_readiness_loading") { screen(ready, WriteReadinessUiState()) }

    @Test
    fun emptyForm() = golden("research_lock_empty") { screen(ready) }

    @Test
    fun validLteForm() = golden("research_lock_form_lte") { screen(filled(lteForm)) }

    @Test
    fun validNrForm() = golden("research_lock_form_nr") { screen(filled(nrForm)) }

    @Test
    fun fieldNotValid() = golden("research_lock_field_not_valid") {
        screen(
            ready.copy(
                form = lteForm.copy(arfcn = "999999", pci = "900"),
                bad = setOf(LockField.ARFCN, LockField.PCI),
            ),
        )
    }

    @Test
    fun sending() = golden("research_lock_sending") { screen(filled(lteForm).copy(submitting = true)) }

    @Test
    fun lockAccepted() = golden("research_lock_result_applied") {
        screen(result(CellLockAction.LOCK, lockTarget, ResearchWriteOutcome.Applied(TxnId(7L), readBack = null)))
    }

    @Test
    fun removalAccepted() = golden("research_lock_result_removed") {
        screen(result(CellLockAction.UNLOCK, unlockTarget, ResearchWriteOutcome.Applied(TxnId(8L), readBack = null)))
    }

    @Test
    fun researchModeWasOff() = golden("research_lock_result_locked") {
        screen(result(CellLockAction.LOCK, lockTarget, ResearchWriteOutcome.Refused(RefusalReason.LOCKED, "")))
    }

    @Test
    fun refused() = golden("research_lock_result_refused") {
        screen(
            result(
                CellLockAction.LOCK,
                lockTarget,
                ResearchWriteOutcome.Refused(RefusalReason.OTHER, "invalid_pci_out_of_range", TxnId(9L)),
            ),
        )
    }

    @Test
    fun notSent() = golden("research_lock_result_not_sent") {
        screen(result(CellLockAction.LOCK, lockTarget, ResearchWriteOutcome.Failed(TxnId(10L), "not_sent:hook_not_loaded")))
    }

    @Test
    fun modemError() = golden("research_lock_result_failed") {
        screen(result(CellLockAction.LOCK, lockTarget, ResearchWriteOutcome.Failed(TxnId(11L), "modem_answered_-1")))
    }

    @Test
    fun resultNotKnown() = golden("research_lock_result_pending") {
        screen(result(CellLockAction.LOCK, lockTarget, ResearchWriteOutcome.Pending(TxnId(12L), "no answer within 10s")))
    }

    @Test
    fun serviceMissingAtSend() = golden("research_lock_result_not_available") {
        screen(result(CellLockAction.LOCK, lockTarget, ResearchWriteOutcome.NotAvailable))
    }

    @Test
    fun auditRowMissing() = golden("research_lock_audit_missing") {
        screen(
            result(CellLockAction.LOCK, lockTarget, ResearchWriteOutcome.Applied(TxnId(13L), readBack = null))
                .copy(auditMissing = true),
        )
    }
}
