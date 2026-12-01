package dev.nightjar.mast.research.masks.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
import dev.nightjar.mast.research.masks.data.DiagMask
import dev.nightjar.mast.research.masks.data.EventRange
import dev.nightjar.mast.research.masks.data.ImportResult
import dev.nightjar.mast.research.masks.data.LogCodeRange
import dev.nightjar.mast.research.masks.data.MaskTrialResult
import dev.nightjar.mast.research.masks.data.PresetOrigin
import dev.nightjar.mast.research.masks.data.SsidRange
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.research.ui.ResearchScaffold
import dev.nightjar.mast.research.ui.ResearchTile
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjChip
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R
import java.util.Locale
import javax.inject.Inject

/** The mask editor with its view model. */
@Composable
fun MaskEditorRoute(onBack: () -> Unit, viewModel: MaskEditorViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    MaskEditorScreen(state = state, onBack = onBack, viewModel = viewModel)
}

@Composable
private fun MaskEditorScreen(state: MaskEditorUiState, onBack: () -> Unit, viewModel: MaskEditorViewModel) {
    MaskEditorContent(
        state = state,
        onBack = onBack,
        onPreset = viewModel::selectPreset,
        onAdd = viewModel::addRange,
        onRemoveLog = viewModel::removeLogRange,
        onRemoveSsid = viewModel::removeSsidRange,
        onRemoveEvent = viewModel::removeEventRange,
        onImport = viewModel::importTemplate,
        onApply = viewModel::tryMask,
        onPutBack = viewModel::putBackMask,
    )
}

/** The mask editor without a view model, for previews and tests. */
@Composable
fun MaskEditorContent(
    state: MaskEditorUiState,
    onBack: () -> Unit,
    onPreset: (String) -> Unit,
    onAdd: (RangeKind, String, Int) -> Boolean,
    onRemoveLog: (LogCodeRange) -> Unit,
    onRemoveSsid: (SsidRange) -> Unit,
    onRemoveEvent: (EventRange) -> Unit,
    onImport: (String) -> Unit,
    onApply: () -> Unit = {},
    onPutBack: () -> Unit = {},
) {
    ResearchScaffold(
        title = stringResource(R.string.research_masks_title),
        subtitle = stringResource(R.string.research_masks_subtitle),
        onBack = onBack,
    ) {
        if (state.loading) {
            NjEmptyLine(stringResource(R.string.research_masks_loading))
            return@ResearchScaffold
        }
        Presets(state, onPreset)
        Templates(state, onImport)
        Summary(state)
        RangeEditor(state, onAdd)
        RangeList(state.draft, onRemoveLog, onRemoveSsid, onRemoveEvent)
        NjButton(
            text = stringResource(R.string.research_masks_apply),
            onClick = onApply,
            enabled = state.applyAvailable,
            modifier = Modifier.fillMaxWidth(),
        )
        if (state.maskApplied) {
            NjButton(
                text = stringResource(R.string.research_masks_put_back),
                onClick = onPutBack,
                enabled = !state.trialRunning,
                style = NjButtonStyle.Tonal,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        NjEmptyLine(stringResource(trialText(state)))
    }
}

/** The line under the trial button: the running trial, the last result, or why the trial is off. */
private fun trialText(state: MaskEditorUiState): Int {
    if (state.trialRunning) return R.string.research_masks_trial_running
    return when (state.trialResult) {
        MaskTrialResult.APPLIED -> R.string.research_masks_trial_applied
        MaskTrialResult.PUT_BACK -> R.string.research_masks_trial_restored
        MaskTrialResult.REFUSED -> R.string.research_masks_trial_refused
        MaskTrialResult.FAILED -> R.string.research_masks_trial_failed
        MaskTrialResult.PUT_BACK_FAILED -> R.string.research_masks_trial_restore_failed
        null -> when (state.trialBlock) {
            TrialBlock.NOT_AVAILABLE -> R.string.research_masks_apply_not_available
            TrialBlock.NOT_A_PROFILE_SET -> R.string.research_masks_trial_profile_only
            TrialBlock.RUNNING -> R.string.research_masks_trial_running
            null -> R.string.research_masks_trial_hint
        }
    }
}

@Composable
private fun Presets(state: MaskEditorUiState, onPreset: (String) -> Unit) {
    NjSectionLabel(title = stringResource(R.string.research_masks_presets))
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        state.presets.forEach { preset ->
            NjChip(
                label = presetLabel(preset.origin, preset.mask.name),
                selected = preset.id == state.selectedPresetId,
                onClick = { onPreset(preset.id) },
            )
        }
    }
}

@Composable
private fun Templates(state: MaskEditorUiState, onImport: (String) -> Unit) {
    NjSectionLabel(title = stringResource(R.string.research_masks_templates))
    when {
        !state.templatesAvailable -> NjEmptyLine(stringResource(R.string.research_masks_not_available))
        state.templates.isEmpty() -> NjEmptyLine(stringResource(R.string.research_masks_templates_none))
        else -> NjGroupedList(items = state.templates) { path ->
            NjRow(
                title = path.substringAfterLast('/'),
                sub = path,
                lead = { NjRowLead(icon = "description") },
                showChevron = true,
                onClick = { onImport(path) },
            )
        }
    }
    state.importResult?.let { result ->
        NjEmptyLine(
            when (result) {
                is ImportResult.Imported ->
                    pluralStringResource(R.plurals.research_masks_import_done, result.skippedFrames, result.skippedFrames)
                ImportResult.NoMask -> stringResource(R.string.research_masks_import_no_mask)
                ImportResult.TooLarge -> stringResource(R.string.research_masks_import_too_large)
                ImportResult.ReadFailed -> stringResource(R.string.research_masks_import_failed)
                ImportResult.NotAvailable -> stringResource(R.string.research_masks_not_available)
            },
        )
    }
}

@Composable
private fun Summary(state: MaskEditorUiState) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val draft = state.draft
    ResearchTile(title = stringResource(R.string.research_masks_draft)) {
        Text(
            stringResource(R.string.research_masks_counts, draft.logCodeCount, draft.ssidCount, draft.eventCount),
            style = type.rowTitle,
            color = colors.text1,
        )
        val estimate = state.estimate
        Text(
            text = when {
                !state.ratesAvailable -> stringResource(R.string.research_masks_estimate_not_available)
                estimate == null -> stringResource(R.string.research_masks_estimate_unknown)
                else -> stringResource(
                    R.string.research_masks_estimate,
                    String.format(Locale.ROOT, "%.0f", estimate.framesPerSecond),
                    estimate.unknownCodes,
                )
            },
            style = type.rowSub,
            color = colors.text2,
        )
        if (estimate?.overFloodGuard == true) {
            Text(stringResource(R.string.research_masks_estimate_flood), style = type.rowSub, color = colors.text1)
        }
    }
}

@Composable
private fun RangeEditor(state: MaskEditorUiState, onAdd: (RangeKind, String, Int) -> Boolean) {
    var kindIndex by rememberSaveable { mutableIntStateOf(0) }
    var text by rememberSaveable { mutableStateOf("") }
    var levels by rememberSaveable { mutableIntStateOf(SsidRange.ALL_LEVELS) }
    val kind = RangeKind.entries[kindIndex.coerceIn(0, RangeKind.entries.lastIndex)]
    val problem = state.inputProblem
    NjSectionLabel(title = stringResource(R.string.research_masks_add))
    NjSegmented(
        segments = listOf(
            NjSegment(stringResource(R.string.research_masks_kind_log)),
            NjSegment(stringResource(R.string.research_masks_kind_ssid)),
            NjSegment(stringResource(R.string.research_masks_kind_event)),
        ),
        selectedIndex = kindIndex,
        onSelect = { kindIndex = it },
    )
    ResearchTextField(
        value = text,
        onValueChange = { text = it.take(MAX_INPUT) },
        label = stringResource(R.string.research_masks_range),
        placeholder = if (kind == RangeKind.LOG_CODE) "0xB0C0-0xB0CF" else "3000-3013",
        mono = true,
        error = problem != null,
        supporting = problem?.let {
            stringResource(
                when (it) {
                    InputProblem.NOT_A_RANGE -> R.string.research_masks_problem_format
                    InputProblem.OUT_OF_BOUNDS -> R.string.research_masks_problem_bounds
                    InputProblem.NO_LEVELS -> R.string.research_masks_problem_levels
                },
            )
        },
    )
    if (kind == RangeKind.SSID) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        ) {
            LEVELS.forEach { (bit, label) ->
                NjChip(
                    label = stringResource(label),
                    selected = levels and bit != 0,
                    onClick = { levels = levels xor bit },
                )
            }
        }
    }
    NjButton(
        text = stringResource(R.string.research_masks_add_button),
        onClick = { if (onAdd(kind, text, levels)) text = "" },
        style = NjButtonStyle.Tonal,
        icon = "add",
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun RangeList(
    draft: DiagMask,
    onRemoveLog: (LogCodeRange) -> Unit,
    onRemoveSsid: (SsidRange) -> Unit,
    onRemoveEvent: (EventRange) -> Unit,
) {
    val remove = stringResource(R.string.research_masks_remove)
    NjSectionLabel(title = stringResource(R.string.research_masks_ranges))
    if (draft.isEmpty) {
        NjEmptyLine(stringResource(R.string.research_masks_empty))
        return
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.card)
            .background(NjMastTheme.colors.surface1),
    ) {
        var first = true
        draft.logCodes.forEach { range ->
            if (!first) Divider()
            first = false
            RangeRow(stringResource(R.string.research_masks_kind_log), hexRange(range.first, range.last), remove) { onRemoveLog(range) }
        }
        draft.ssids.forEach { range ->
            if (!first) Divider()
            first = false
            RangeRow(
                stringResource(R.string.research_masks_kind_ssid),
                "${decRange(range.first, range.last)} · ${levelText(range.levels)}",
                remove,
            ) { onRemoveSsid(range) }
        }
        draft.events.forEach { range ->
            if (!first) Divider()
            first = false
            RangeRow(stringResource(R.string.research_masks_kind_event), decRange(range.first, range.last), remove) { onRemoveEvent(range) }
        }
    }
}

@Composable
private fun RangeRow(kind: String, value: String, removeLabel: String, onRemove: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = NjMastTheme.spacing.l, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(kind, style = NjMastTheme.type.rowSub, color = NjMastTheme.colors.text2)
            Text(value, style = NjMastTheme.type.mono, color = NjMastTheme.colors.text1)
        }
        NjButton(text = removeLabel, onClick = onRemove, style = NjButtonStyle.Tonal, icon = "close")
    }
}

@Composable
private fun Divider() {
    HorizontalDivider(thickness = 1.dp, color = NjMastTheme.colors.line)
}

@Composable
private fun presetLabel(origin: PresetOrigin, name: String): String = when (origin) {
    PresetOrigin.PROFILE -> stringResource(R.string.research_masks_preset_profile, name)
    PresetOrigin.BUILT_IN -> name
    PresetOrigin.TEMPLATE -> stringResource(R.string.research_masks_preset_template, name)
}

@Composable
private fun levelText(levels: Int): String =
    LEVELS.filter { (bit, _) -> levels and bit != 0 }.map { (_, label) -> stringResource(label) }.joinToString(", ")

private fun hexRange(first: Int, last: Int): String =
    if (first == last) "0x%04X".format(Locale.ROOT, first) else "0x%04X-0x%04X".format(Locale.ROOT, first, last)

private fun decRange(first: Int, last: Int): String = if (first == last) "$first" else "$first-$last"

private val LEVELS = listOf(
    SsidRange.LOW to R.string.research_masks_level_low,
    SsidRange.MEDIUM to R.string.research_masks_level_medium,
    SsidRange.HIGH to R.string.research_masks_level_high,
    SsidRange.ERROR to R.string.research_masks_level_error,
    SsidRange.FATAL to R.string.research_masks_level_fatal,
)

private const val MAX_INPUT = 40

/** The mask editor in the Research tools. */
internal class MaskEditorTool @Inject constructor() : ResearchTool {
    override val id: String = "log-masks"
    override val titleRes: Int = R.string.research_masks_title
    override val summaryRes: Int = R.string.research_masks_summary
    override val icon: String = "tune"
    override val order: Int = 50
    override val group: ResearchToolGroup = ResearchToolGroup.MODEM
    override val route: ResearchRoute = ResearchRoute.LogMasks

    @Composable
    override fun Content(route: ResearchRoute, navigator: FeatureNavigator) {
        MaskEditorRoute(onBack = navigator::back)
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class MaskEditorToolModule {
    @Binds
    @IntoSet
    abstract fun tool(tool: MaskEditorTool): ResearchTool
}
