package dev.nightjar.mast.research.celllock

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.livelog.ui.ResearchTextField
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.research.ui.ResearchMonoRow
import dev.nightjar.mast.research.ui.ResearchScaffold
import dev.nightjar.mast.research.ui.ResearchSwitchRow
import dev.nightjar.mast.research.ui.ResearchTile
import dev.nightjar.mast.research.unlock.WriteReadinessPanel
import dev.nightjar.mast.research.unlock.WriteReadinessUiState
import dev.nightjar.mast.research.unlock.WriteReadinessViewModel
import dev.nightjar.mast.research.write.RefusalReason
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjChip
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R
import javax.inject.Inject

/** What the controls of the lock screen do. */
data class CellLockActions(
    val onSim: (Int) -> Unit,
    val onNetType: (LockNetType) -> Unit,
    val onField: (LockField, String) -> Unit,
    val onEnforce: (Boolean) -> Unit,
    val onGsm1900: (Boolean) -> Unit,
    val onLock: () -> Unit,
    val onUnlock: () -> Unit,
    val onDismiss: () -> Unit,
)

/** The cell and band lock with its view models. */
@Composable
fun CellBandLockRoute(
    onBack: () -> Unit,
    viewModel: CellBandLockViewModel = hiltViewModel(),
    readiness: WriteReadinessViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val readinessState by readiness.uiState.collectAsStateWithLifecycle()
    CellBandLockScreen(
        state = state,
        readiness = readinessState,
        onBack = onBack,
        actions = CellLockActions(
            onSim = viewModel::setSim,
            onNetType = viewModel::setNetType,
            onField = viewModel::setField,
            onEnforce = viewModel::setEnforce,
            onGsm1900 = viewModel::setGsm1900,
            onLock = viewModel::lock,
            onUnlock = viewModel::unlock,
            onDismiss = viewModel::dismissResult,
        ),
    )
}

/** The cell and band lock without view models, for previews and tests. */
@Composable
fun CellBandLockScreen(
    state: CellBandLockUiState,
    readiness: WriteReadinessUiState,
    onBack: () -> Unit,
    actions: CellLockActions,
) {
    ResearchScaffold(
        title = stringResource(R.string.research_lock_title),
        subtitle = stringResource(R.string.research_lock_subtitle),
        onBack = onBack,
    ) {
        WriteReadinessPanel(readiness)
        if (!state.bound || !state.lockAvailable) {
            NjEmptyLine(stringResource(R.string.research_lock_not_available), icon = "lock")
        }
        val editable = state.bound && !state.submitting
        Targets(state, editable, actions)
        CellFields(state, editable && state.lockAvailable, actions)
        AdvancedFields(state, editable && state.lockAvailable, actions)
        val open = readiness.canWrite
        Buttons(state, open, actions)
        Result(state, actions)
    }
}

@Composable
private fun Targets(state: CellBandLockUiState, enabled: Boolean, actions: CellLockActions) {
    NjSectionLabel(title = stringResource(R.string.research_lock_sim))
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        for (sim in CellLockRequest.SIM_SLOTS) {
            NjChip(
                label = stringResource(R.string.research_lock_sim_name, sim + 1),
                selected = state.form.sim == sim,
                onClick = { if (enabled) actions.onSim(sim) },
            )
        }
    }
    NjSectionLabel(title = stringResource(R.string.research_lock_net_type))
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        for (type in LockNetType.entries) {
            NjChip(
                label = stringResource(netTypeName(type)),
                selected = state.form.netType == type,
                onClick = { if (enabled) actions.onNetType(type) },
            )
        }
    }
}

@Composable
private fun CellFields(state: CellBandLockUiState, enabled: Boolean, actions: CellLockActions) {
    val form = state.form
    NjSectionLabel(title = stringResource(R.string.research_lock_cell))
    NumberField(R.string.research_lock_arfcn, form.arfcn, form.netType.maxArfcn, LockField.ARFCN, state, enabled, actions)
    NumberField(R.string.research_lock_pci, form.pci, form.netType.maxPci, LockField.PCI, state, enabled, actions)
    NumberField(R.string.research_lock_band, form.band, CellLockInput.MAX_BAND, LockField.BAND, state, enabled, actions)
}

@Composable
private fun AdvancedFields(state: CellBandLockUiState, enabled: Boolean, actions: CellLockActions) {
    val form = state.form
    NjSectionLabel(title = stringResource(R.string.research_lock_advanced))
    NumberField(R.string.research_lock_scs, form.scs, CellLockInput.MAX_CODE, LockField.SCS, state, enabled, actions)
    NumberField(R.string.research_lock_mode, form.lockMode, CellLockInput.MAX_CODE, LockField.LOCK_MODE, state, enabled, actions)
    ResearchSwitchRow(
        title = stringResource(R.string.research_lock_enforce),
        checked = form.enforce,
        onChange = actions.onEnforce,
        enabled = enabled,
    )
    ResearchSwitchRow(
        title = stringResource(R.string.research_lock_gsm1900),
        checked = form.enableGsm1900,
        onChange = actions.onGsm1900,
        enabled = enabled,
    )
}

@Composable
private fun NumberField(
    @StringRes label: Int,
    value: String,
    max: Int,
    field: LockField,
    state: CellBandLockUiState,
    enabled: Boolean,
    actions: CellLockActions,
) {
    ResearchTextField(
        value = value,
        onValueChange = { actions.onField(field, it) },
        label = stringResource(label),
        mono = true,
        keyboardType = KeyboardType.Number,
        enabled = enabled,
        error = field in state.bad,
        supporting = stringResource(R.string.research_lock_range, max),
    )
}

@Composable
private fun Buttons(state: CellBandLockUiState, researchOn: Boolean, actions: CellLockActions) {
    val idle = state.bound && !state.submitting && researchOn
    NjButton(
        text = stringResource(R.string.research_lock_button),
        onClick = actions.onLock,
        enabled = idle && state.lockAvailable && state.canSubmit,
        icon = "lock",
        modifier = Modifier.fillMaxWidth(),
    )
    // A removal needs no available lock service: the user must always be able to take a lock off.
    NjButton(
        text = stringResource(R.string.research_lock_remove),
        onClick = actions.onUnlock,
        enabled = idle,
        style = NjButtonStyle.Secondary,
        icon = "lock_open",
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun Result(state: CellBandLockUiState, actions: CellLockActions) {
    if (state.submitting) {
        NjEmptyLine(stringResource(R.string.research_lock_running))
        return
    }
    val last = state.last
    if (last == null) {
        NjEmptyLine(stringResource(R.string.research_lock_hint))
        return
    }
    ResearchTile(title = stringResource(resultTitle(last.action))) {
        NjEmptyLine(stringResource(outcomeText(last.action, last.outcome)))
        ResearchMonoRow(title = last.target, sub = outcomeDetail(last.outcome))
        if (state.auditMissing) NjEmptyLine(stringResource(R.string.research_lock_audit_missing))
    }
    NjButton(
        text = stringResource(R.string.research_lock_close),
        onClick = actions.onDismiss,
        style = NjButtonStyle.Text,
    )
}

@StringRes
private fun netTypeName(type: LockNetType): Int = when (type) {
    LockNetType.LTE -> R.string.research_lock_net_lte
    LockNetType.NR -> R.string.research_lock_net_nr
}

@StringRes
private fun resultTitle(action: CellLockAction): Int = when (action) {
    CellLockAction.LOCK -> R.string.research_lock_result_lock
    CellLockAction.UNLOCK -> R.string.research_lock_result_unlock
}

/** The sentence about the answer. */
@StringRes
internal fun outcomeText(action: CellLockAction, outcome: ResearchWriteOutcome): Int = when (outcome) {
    ResearchWriteOutcome.NotAvailable -> R.string.research_lock_out_not_available
    is ResearchWriteOutcome.Refused ->
        if (outcome.reason == RefusalReason.LOCKED) R.string.research_lock_out_locked else R.string.research_lock_out_refused
    is ResearchWriteOutcome.Applied ->
        if (action == CellLockAction.LOCK) R.string.research_lock_out_applied_lock else R.string.research_lock_out_applied_unlock
    is ResearchWriteOutcome.Failed ->
        if (outcome.error.startsWith(NOT_SENT)) R.string.research_lock_out_not_sent else R.string.research_lock_out_failed
    is ResearchWriteOutcome.Pending -> R.string.research_lock_out_pending
}

/** The short code under the sentence: the reason of the refusal, the failure or the unknown result. Null when there is none. */
internal fun outcomeDetail(outcome: ResearchWriteOutcome): String? = when (outcome) {
    is ResearchWriteOutcome.Refused -> outcome.detail.ifBlank { null }
    is ResearchWriteOutcome.Failed -> outcome.error.ifBlank { null }
    is ResearchWriteOutcome.Pending -> outcome.detail.ifBlank { null }
    is ResearchWriteOutcome.Applied, ResearchWriteOutcome.NotAvailable -> null
}

/** The start of the failure text of a request that the hook did not send. */
internal const val NOT_SENT: String = "not_sent"

/** The cell and band lock in the Research tools. */
internal class CellBandLockTool @Inject constructor() : ResearchTool {
    override val id: String = "cell-band-lock"
    override val titleRes: Int = R.string.research_lock_title
    override val summaryRes: Int = R.string.research_lock_summary
    override val icon: String = "lock"
    override val order: Int = 30
    override val group: ResearchToolGroup = ResearchToolGroup.MODEM
    override val route: ResearchRoute = ResearchRoute.CellBandLock

    @Composable
    override fun Content(route: ResearchRoute, navigator: FeatureNavigator) {
        CellBandLockRoute(onBack = navigator::back)
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class CellBandLockToolModule {
    @Binds
    @IntoSet
    abstract fun tool(tool: CellBandLockTool): ResearchTool
}
