package dev.nightjar.mast.ui.health.ui

import android.content.ActivityNotFoundException
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.ui.design.component.kit.NjBadgeTone
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjHeaderCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjStep
import dev.nightjar.mast.ui.design.component.kit.NjStepper
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.health.R
import dev.nightjar.mast.ui.health.state.lsposed.GuideStep
import dev.nightjar.mast.ui.health.state.lsposed.GuideStepState
import dev.nightjar.mast.ui.health.state.lsposed.LsposedRowState
import dev.nightjar.mast.ui.health.state.lsposed.guideStates
import dev.nightjar.mast.ui.health.state.lsposed.lsposedLaunchIntent
import dev.nightjar.mast.ui.health.state.lsposed.readLsposedScope
import dev.nightjar.mast.ui.health.vm.BootModuleAccess
import dev.nightjar.mast.ui.health.vm.HealthUiState
import dev.nightjar.mast.ui.health.vm.RootAccess

/**
 * The LSPosed guide page of the Monitoring screen: the header with the plug-in state, the access
 * list, the four install steps with what NightJar can say about each, the features that the plug-in
 * adds, and the limit. NightJar cannot look inside LSPosed, so each step comes only from whether the
 * plug-in reports. An unknown state reads as not active.
 */
@Composable
fun LsposedGuideScreen(state: HealthUiState, actions: MonitoringActions) {
    val context = LocalContext.current
    val spacing = NjMastTheme.spacing
    val row = state.access.lsposed ?: LsposedRowState.NOT_ACTIVE
    val scope = remember(context) { readLsposedScope(context) }
    val launch = remember(context) { lsposedLaunchIntent(context.packageManager) }
    val names = remember(state.lsposedFeatureKeys, context) { featureNames(context, state.lsposedFeatureKeys) }
    Column(modifier = Modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        NjTopBar(title = stringResource(R.string.lsposed_guide_title), onBack = actions.onClosePage)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide),
            verticalArrangement = Arrangement.spacedBy(spacing.l),
        ) {
            val adds = if (names.isEmpty()) {
                stringResource(R.string.lsposed_guide_sub_optional)
            } else {
                pluralStringResource(R.plurals.lsposed_guide_sub_adds, names.size, names.size)
            }
            NjHeaderCard(
                title = stringResource(row.wordRes()),
                icon = "extension",
                tone = if (row == LsposedRowState.ACTIVE) NjBadgeTone.Ok else NjBadgeTone.Neutral,
                subLines = listOf(adds, stringResource(R.string.lsposed_guide_sub_without)),
            )
            AccessRows(state)
            Steps(row, scope, launch != null) {
                try {
                    launch?.let { context.startActivity(it) }
                } catch (_: ActivityNotFoundException) {
                    // The manager went away after the lookup. The step text names the manual way.
                } catch (_: SecurityException) {
                    // Android refused the launch. The step text names the manual way.
                }
            }
            Adds(state.lsposedFeatureKeys, names)
        }
    }
}

@Composable
private fun AccessRows(state: HealthUiState) {
    val access = state.access
    val items = listOf(
        Triple(
            R.string.part_root,
            access.root == RootAccess.GRANTED,
            when (access.root) {
                RootAccess.GRANTED -> R.string.access_root_granted
                RootAccess.NOT_GRANTED -> R.string.access_root_not_granted
                RootAccess.NOT_KNOWN -> R.string.access_not_known
            },
        ),
        Triple(
            R.string.part_boot_module,
            access.bootModule == BootModuleAccess.INSTALLED,
            when (access.bootModule) {
                BootModuleAccess.INSTALLED -> R.string.access_boot_installed
                BootModuleAccess.NOT_INSTALLED -> R.string.access_boot_not_installed
                BootModuleAccess.NOT_KNOWN -> R.string.access_not_known
            },
        ),
        Triple(
            R.string.access_lsposed,
            access.lsposed == LsposedRowState.ACTIVE,
            access.lsposed.wordRes(),
        ),
    )
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.lsposed_guide_access),
            aside = stringResource(R.string.monitoring_access_aside, access.doneCount),
        )
        NjGroupedList(items = items) { (title, done, word) ->
            NjRow(
                title = stringResource(title),
                sub = stringResource(word),
                lead = { NjRowLead(if (done) "check_circle" else "radio_button_unchecked") },
            )
        }
    }
}

@Composable
private fun Steps(row: LsposedRowState, scope: List<String>?, canOpen: Boolean, onOpen: () -> Unit) {
    val states = guideStates(row)
    val scopeText = scope?.joinToString(", ") ?: stringResource(R.string.lsposed_guide_scope_not_known)
    val steps = GuideStep.entries.map { step ->
        val state = states.getValue(step)
        val detail = when (step) {
            GuideStep.INSTALL -> stringResource(R.string.lsposed_guide_install_body)
            GuideStep.ENABLE -> listOf(
                stringResource(R.string.lsposed_guide_enable_body),
                stringResource(R.string.lsposed_guide_enable_no_open).takeIf { !canOpen && state != GuideStepState.DONE },
            ).filterNotNull().joinToString(" ")
            GuideStep.SCOPE -> stringResource(R.string.lsposed_guide_scope_step_body) + "\n" + scopeText
            GuideStep.RESTART -> stringResource(R.string.lsposed_guide_restart_body)
        }
        val open = step == GuideStep.ENABLE && state != GuideStepState.DONE && canOpen
        NjStep(
            title = stringResource(step.titleRes()),
            detail = detail,
            done = state == GuideStepState.DONE,
            status = stringResource(state.wordRes()),
            actionLabel = if (open) stringResource(R.string.lsposed_guide_open) else null,
            onAction = onOpen,
            actionIcon = "open_in_new",
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.lsposed_guide_steps))
        NjCard { NjStepper(steps = steps) }
    }
}

private fun GuideStep.titleRes(): Int = when (this) {
    GuideStep.INSTALL -> R.string.lsposed_guide_install_title
    GuideStep.ENABLE -> R.string.lsposed_guide_enable_title
    GuideStep.SCOPE -> R.string.lsposed_guide_scope_step_title
    GuideStep.RESTART -> R.string.lsposed_guide_restart_title
}

private fun GuideStepState.wordRes(): Int = when (this) {
    GuideStepState.DONE -> R.string.lsposed_guide_state_done
    GuideStepState.WAITING -> R.string.lsposed_guide_state_waiting
    GuideStepState.PARTLY -> R.string.lsposed_guide_state_partly
    GuideStepState.NOT_SEEN -> R.string.lsposed_guide_state_not_seen
}

@Composable
private fun Adds(keys: List<String>?, names: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.lsposed_guide_adds))
        when {
            keys == null -> NjEmptyLine(text = stringResource(R.string.lsposed_guide_adds_loading))
            names.isEmpty() -> NjEmptyLine(text = stringResource(R.string.lsposed_guide_adds_not_known))
            else -> NjGroupedList(items = names) { name ->
                NjRow(title = name, lead = { NjRowLead("extension") })
            }
        }
    }
}

/** The display names of the feature title keys that this build holds. A key with no string is dropped. */
@Suppress("DiscouragedApi")
private fun featureNames(context: Context, keys: List<String>?): List<String> = keys.orEmpty().mapNotNull { key ->
    val id = context.resources.getIdentifier(key, "string", context.packageName)
    if (id != 0) context.resources.getString(id) else null
}
