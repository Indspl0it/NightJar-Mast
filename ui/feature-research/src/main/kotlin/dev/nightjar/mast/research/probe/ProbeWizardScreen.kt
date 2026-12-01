package dev.nightjar.mast.research.probe

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.research.ui.ResearchScaffold
import dev.nightjar.mast.research.ui.ResearchStep
import dev.nightjar.mast.research.ui.ResearchSteps
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonRow
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R
import javax.inject.Inject

/** The probe wizard with its view model. Back goes to the previous page, then leaves the tool. */
@Composable
fun ProbeWizardRoute(onBack: () -> Unit, viewModel: ProbeWizardViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val shareTitle = stringResource(R.string.research_probe_share_title)
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(YAML_MIME)) { uri ->
        if (uri != null) viewModel.save(uri)
    }
    BackHandler(enabled = state.page != WizardPage.INTRO) { viewModel.previous() }
    ProbeWizardScreen(
        state = state,
        onBack = { if (!viewModel.previous()) onBack() },
        actions = ProbeActions(
            onNext = viewModel::next,
            onRerun = viewModel::rerun,
            onCancel = viewModel::cancel,
            onSave = { create.launch(FILE_NAME) },
            onShare = {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, FILE_NAME)
                    putExtra(Intent.EXTRA_TEXT, state.yaml)
                }
                runCatching { context.startActivity(Intent.createChooser(send, shareTitle)) }
            },
            onDone = onBack,
        ),
    )
}

/** What the wizard controls do. */
data class ProbeActions(
    val onNext: () -> Unit,
    val onRerun: () -> Unit,
    val onCancel: () -> Unit,
    val onSave: () -> Unit,
    val onShare: () -> Unit,
    val onDone: () -> Unit,
)

/** The probe wizard without a view model, for previews and tests. */
@Composable
fun ProbeWizardScreen(state: ProbeWizardUiState, onBack: () -> Unit, actions: ProbeActions) {
    ResearchScaffold(
        title = stringResource(R.string.research_probe_title),
        subtitle = stringResource(R.string.research_probe_page, state.page.ordinal + 1, WizardPage.entries.size),
        onBack = onBack,
    ) {
        ResearchSteps(
            WizardPage.entries.map { page ->
                ResearchStep(
                    label = stringResource(pageLabel(page)),
                    done = page.ordinal < state.page.ordinal,
                    current = page == state.page,
                )
            },
        )
        when (state.page) {
            WizardPage.INTRO -> IntroPage(state)
            WizardPage.RUN -> RunPage(state, actions)
            WizardPage.CAPABILITIES -> CapabilityPage(state)
            WizardPage.DRAFT -> DraftPage(state)
            WizardPage.SAVE -> SavePage(state, actions)
        }
        if (state.page != WizardPage.SAVE) {
            NjButton(
                text = stringResource(if (state.page == WizardPage.INTRO) R.string.research_probe_start else R.string.research_probe_next),
                onClick = actions.onNext,
                enabled = state.canGoNext,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun IntroPage(state: ProbeWizardUiState) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.research_probe_intro_title))
        NjGroupedList(items = ProbeStep.entries) { step ->
            NjRow(title = stringResource(stepLabel(step)), lead = { NjRowLead(icon = "search") })
        }
        NjEmptyLine(stringResource(R.string.research_probe_intro_local))
        if (!state.available) {
            NjEmptyLine(stringResource(R.string.research_probe_not_available))
        }
    }
}

@Composable
private fun RunPage(state: ProbeWizardUiState, actions: ProbeActions) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.research_probe_run_title))
        StepList(state)
        if (state.running) {
            NjButton(
                text = stringResource(R.string.research_probe_cancel),
                onClick = actions.onCancel,
                style = NjButtonStyle.Tonal,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            NjButton(
                text = stringResource(R.string.research_probe_rerun),
                onClick = actions.onRerun,
                style = NjButtonStyle.Tonal,
                icon = "replay",
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun StepList(state: ProbeWizardUiState) {
    NjGroupedList(items = state.rows) { row ->
        NjRow(
            title = stringResource(stepLabel(row.step)),
            lead = { NjRowLead(icon = statusIcon(row.status)) },
            end = stringResource(statusLabel(row.status)),
        )
    }
}

@Composable
private fun CapabilityPage(state: ProbeWizardUiState) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        StepList(state)
        CapabilityList(state)
    }
}

@Composable
private fun CapabilityList(state: ProbeWizardUiState) {
    NjSectionLabel(title = stringResource(R.string.research_probe_caps_title))
    if (state.capabilities.isEmpty()) {
        NjEmptyLine(stringResource(R.string.research_probe_caps_none))
        return
    }
    NjGroupedList(items = state.capabilities) { cap ->
        val tier = capabilityTierText(cap.tier)
        NjRow(
            title = capabilityName(cap.id),
            sub = if (cap.available) {
                stringResource(R.string.research_probe_cap_tier, tier)
            } else {
                stringResource(R.string.research_probe_cap_missing, tier, capabilityReasonText(cap.reason))
            },
            // A part that this phone does not offer is not a fault: a neutral dash, not a block mark.
            lead = { NjRowLead(icon = if (cap.available) "check" else "remove") },
            end = stringResource(if (cap.available) R.string.research_probe_cap_yes else R.string.research_probe_cap_no),
        )
    }
}

/** The plain name of a capability. An id that is not known is shown as words, never as the raw id. */
@Composable
private fun capabilityName(id: String): String = when (id) {
    "obs.qmi.console" -> stringResource(R.string.research_probe_cap_qmi_console)
    "obs.raw.diag" -> stringResource(R.string.research_probe_cap_raw_diag)
    "obs.modem.build" -> stringResource(R.string.research_probe_cap_modem_build)
    "obs.ota.plaintext" -> stringResource(R.string.research_probe_cap_ota_plaintext)
    "obs.efs.read" -> stringResource(R.string.research_probe_cap_efs_read)
    else -> asWords(id)
}

/** The part of NightJar that provides a capability, from its level code. */
@Composable
private fun capabilityTierText(tier: String): String = when (tier) {
    "L0" -> stringResource(R.string.research_probe_tier_app)
    "L1" -> stringResource(R.string.research_probe_tier_bridge)
    "L2" -> stringResource(R.string.research_probe_tier_boot)
    "L3" -> stringResource(R.string.research_probe_tier_hook)
    else -> asWords(tier)
}

/** Why a capability is not available, in words. */
@Composable
private fun capabilityReasonText(reason: String?): String = when (reason) {
    null, "" -> stringResource(R.string.research_probe_cap_no_reason)
    "no_qrtr_services" -> stringResource(R.string.research_probe_reason_no_qrtr)
    "diag_not_reachable" -> stringResource(R.string.research_probe_reason_diag_closed)
    "no_build_id" -> stringResource(R.string.research_probe_reason_no_build)
    "not_sampled_by_bridge" -> stringResource(R.string.research_probe_reason_not_sampled)
    "efs_not_readable" -> stringResource(R.string.research_probe_reason_efs_closed)
    else -> asWords(reason)
}

/** A code such as `obs.efs.read` as words, for a code that has no text of its own. */
private fun asWords(code: String): String =
    code.replace('.', ' ').replace('_', ' ').trim().replaceFirstChar { it.uppercase() }

@Composable
private fun DraftPage(state: ProbeWizardUiState) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        DraftSection(state)
    }
}

@Composable
private fun DraftSection(state: ProbeWizardUiState) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    NjSectionLabel(title = stringResource(R.string.research_probe_draft_title))
    // YAML is machine text: mono, on a filled surface, scrolls sideways instead of wrapping.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.tile)
            .background(colors.surface1)
            .padding(NjMastTheme.spacing.m)
            .horizontalScroll(rememberScrollState()),
    ) {
        state.yaml.lineSequence().forEach { line -> Text(line, style = type.mono, color = colors.text2) }
    }
    NjSectionLabel(title = stringResource(R.string.research_probe_lint_title))
    val none = state.builtInIssues.isEmpty() && state.lintIssues.isEmpty()
    NjGroupedList(items = lintLines(state)) { line ->
        NjRow(title = line.text, lead = { NjRowLead(icon = line.icon) })
    }
    if (none && !state.linterAvailable) {
        NjEmptyLine(stringResource(R.string.research_probe_lint_not_available))
    }
}

private data class LintLine(val text: String, val icon: String)

@Composable
private fun lintLines(state: ProbeWizardUiState): List<LintLine> {
    val none = state.builtInIssues.isEmpty() && state.lintIssues.isEmpty()
    val builtIn = state.builtInIssues.map { issue ->
        LintLine(
            stringResource(
                when (issue) {
                    BuiltInIssue.HAS_NV_ALLOWLIST -> R.string.research_probe_lint_nv
                    BuiltInIssue.NO_MODEL -> R.string.research_probe_lint_model
                    BuiltInIssue.NO_CAPABILITIES -> R.string.research_probe_lint_caps
                },
            ),
            "info",
        )
    }
    val linted = state.lintIssues.map { issue ->
        LintLine(
            stringResource(if (issue.error) R.string.research_probe_lint_error else R.string.research_probe_lint_warning, issue.message),
            "info",
        )
    }
    return if (none) listOf(LintLine(stringResource(R.string.research_probe_lint_ok), "check")) else builtIn + linted
}

@Composable
private fun SavePage(state: ProbeWizardUiState, actions: ProbeActions) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.research_probe_run_title))
        StepList(state)
        CapabilityList(state)
        DraftSection(state)
        NjButtonRow {
            NjButton(
                text = stringResource(R.string.research_probe_save),
                onClick = actions.onSave,
                enabled = state.yaml.isNotEmpty(),
                icon = "description",
            )
            NjButton(
                text = stringResource(R.string.research_probe_share),
                onClick = actions.onShare,
                enabled = state.yaml.isNotEmpty(),
                style = NjButtonStyle.Tonal,
                icon = "ios_share",
            )
        }
        when (state.save) {
            SaveState.SAVED -> NjEmptyLine(stringResource(R.string.research_probe_saved), icon = "check")
            SaveState.FAILED -> NjEmptyLine(stringResource(R.string.research_probe_save_failed))
            SaveState.IDLE -> Unit
        }
        NjButton(
            text = stringResource(R.string.research_probe_done),
            onClick = actions.onDone,
            style = NjButtonStyle.Tonal,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun pageLabel(page: WizardPage): Int = when (page) {
    WizardPage.INTRO -> R.string.research_probe_page_start
    WizardPage.RUN -> R.string.research_probe_page_probe
    WizardPage.CAPABILITIES -> R.string.research_probe_page_results
    WizardPage.DRAFT -> R.string.research_probe_page_draft
    WizardPage.SAVE -> R.string.research_probe_page_save
}

private fun stepLabel(step: ProbeStep): Int = when (step) {
    ProbeStep.QRTR_SERVICES -> R.string.research_probe_step_qrtr
    ProbeStep.DIAG_REACH -> R.string.research_probe_step_diag
    ProbeStep.OTA_LOG_ENCRYPTION -> R.string.research_probe_step_ota
    ProbeStep.IRADIO_VERSION -> R.string.research_probe_step_iradio
    ProbeStep.EFS_TREE -> R.string.research_probe_step_efs
    ProbeStep.OEM_RIL -> R.string.research_probe_step_oem
}

private fun statusLabel(status: StepStatus): Int = when (status) {
    StepStatus.WAITING -> R.string.research_probe_status_waiting
    StepStatus.RUNNING -> R.string.research_probe_status_running
    StepStatus.FOUND -> R.string.research_probe_status_found
    StepStatus.NOT_FOUND -> R.string.research_probe_status_not_found
    StepStatus.FAILED -> R.string.research_probe_status_failed
}

// No status uses a fault mark: a step that finds nothing or gets no answer is a fact about this phone.
private fun statusIcon(status: StepStatus): String = when (status) {
    StepStatus.WAITING -> "hourglass_top"
    StepStatus.RUNNING -> "search"
    StepStatus.FOUND -> "check_circle"
    StepStatus.NOT_FOUND -> "remove_circle_outline"
    StepStatus.FAILED -> "help"
}

private const val YAML_MIME = "application/yaml"
private const val FILE_NAME = "nightjar-profile-draft.yaml"

/** The probe wizard in the Research tools. */
internal class ProbeWizardTool @Inject constructor() : ResearchTool {
    override val id: String = "probe"
    override val titleRes: Int = R.string.research_probe_title
    override val summaryRes: Int = R.string.research_probe_summary
    override val icon: String = "science"
    override val order: Int = 40
    override val group: ResearchToolGroup = ResearchToolGroup.MODEM
    override val route: ResearchRoute = ResearchRoute.ProbeWizard

    @Composable
    override fun Content(route: ResearchRoute, navigator: FeatureNavigator) {
        ProbeWizardRoute(onBack = navigator::back)
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class ProbeWizardToolModule {
    @Binds
    @IntoSet
    abstract fun tool(tool: ProbeWizardTool): ResearchTool
}
