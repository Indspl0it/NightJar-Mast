package dev.nightjar.mast.ui.onboarding.guide

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.ui.design.component.kit.NjBadgeTone
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjHeaderCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjStep
import dev.nightjar.mast.ui.design.component.kit.NjStepper
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.R
import dev.nightjar.mast.ui.onboarding.check.DeviceCheckViewModel
import dev.nightjar.mast.ui.onboarding.check.model.AddonKind
import dev.nightjar.mast.ui.onboarding.check.model.CheckRowKind
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckUiState
import dev.nightjar.mast.ui.onboarding.check.model.RowState

/**
 * What the LSPosed guide shows about this phone. A null value is not known and reads neutral.
 *
 * @property root true when root is granted.
 * @property bootModule true when the boot module is installed.
 * @property lsposed true when the LSPosed plug-in is active.
 */
internal data class LsposedGuideState(
    val root: Boolean?,
    val bootModule: Boolean?,
    val lsposed: Boolean?,
) {
    companion object {
        /** The guide state of a device check state. */
        fun of(state: DeviceCheckUiState): LsposedGuideState {
            val root = state.rows.firstOrNull { it.kind == CheckRowKind.ROOT }?.state?.let {
                when (it) {
                    RowState.PASSED -> true
                    RowState.FAILED -> false
                    else -> null
                }
            }
            return LsposedGuideState(
                root = root,
                bootModule = state.addons.firstOrNull { it.kind == AddonKind.BOOT_MODULE }?.present,
                lsposed = state.addons.firstOrNull { it.kind == AddonKind.LSPOSED }?.present,
            )
        }
    }
}

/** The LSPosed guide with the live state of this phone. Used by the Guide route and by the Access step. */
@Composable
fun LsposedGuideScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val viewModel: DeviceCheckViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val launch = remember(context) { lsposedLaunchIntent(context) }
    LsposedGuideContent(
        state = LsposedGuideState.of(state),
        onOpenLsposed = launch?.let { intent -> { context.startActivity(intent) } },
        onBack = onBack,
        modifier = modifier,
    )
}

/**
 * The intent that opens the LSPosed manager, or null when no launcher activity of it exists. The step
 * then shows no button: the user finds LSPosed in Magisk.
 */
private fun lsposedLaunchIntent(context: Context): Intent? =
    context.packageManager.getLaunchIntentForPackage(LSPOSED_PACKAGE)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

private const val LSPOSED_PACKAGE = "org.lsposed.manager"

/** The stateless LSPosed guide, for tests. */
@Composable
internal fun LsposedGuideContent(
    state: LsposedGuideState,
    onOpenLsposed: (() -> Unit)?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = NjMastTheme.colors
    val active = state.lsposed == true
    GuideFrame(
        title = stringResource(R.string.guide_lsposed_title),
        onBack = onBack,
        modifier = modifier,
    ) {
        NjHeaderCard(
            title = stringResource(if (active) R.string.guide_lsposed_active else R.string.guide_lsposed_not_active),
            icon = "extension",
            tone = if (active) NjBadgeTone.Ok else NjBadgeTone.Neutral,
            subLines = listOf(
                stringResource(R.string.guide_lsposed_optional),
                stringResource(R.string.guide_lsposed_without),
            ),
        )
        NjSectionLabel(title = stringResource(R.string.guide_lsposed_access), aside = stringResource(R.string.guide_lsposed_access_aside))
        NjCard(flush = true) {
            AccessLine(R.string.device_check_root_title, state.root, R.string.device_check_granted, R.string.device_check_not_granted)
            AccessLine(R.string.device_check_boot_title, state.bootModule, R.string.device_check_boot_installed, R.string.device_check_boot_not_installed)
            AccessLine(R.string.device_check_lsposed_title, state.lsposed, R.string.device_check_lsposed_active, R.string.guide_lsposed_not_active)
        }
        NjSectionLabel(title = stringResource(R.string.guide_lsposed_steps))
        NjStepper(
            steps = listOf(
                NjStep(
                    title = stringResource(R.string.guide_lsposed_step_install),
                    detail = stringResource(R.string.guide_lsposed_step_install_line),
                    done = active,
                ),
                NjStep(
                    title = stringResource(R.string.guide_lsposed_step_enable),
                    detail = stringResource(R.string.guide_lsposed_step_enable_line),
                    done = active,
                    actionLabel = if (onOpenLsposed != null && !active) stringResource(R.string.guide_lsposed_open) else null,
                    onAction = onOpenLsposed,
                    actionIcon = "open_in_new",
                ),
                NjStep(
                    title = stringResource(R.string.guide_lsposed_step_scope),
                    detail = stringResource(R.string.guide_lsposed_step_scope_line),
                    done = active,
                    status = stringResource(R.string.guide_lsposed_scope_apps),
                ),
                NjStep(
                    title = stringResource(R.string.guide_lsposed_step_restart),
                    detail = stringResource(R.string.guide_lsposed_step_restart_line),
                    done = active,
                ),
            ),
        )
        NjSectionLabel(title = stringResource(R.string.guide_lsposed_adds))
        NjCard(flush = true) {
            ADDS.forEach { (icon, title, line) ->
                NjRow(
                    title = stringResource(title),
                    sub = stringResource(line),
                    lead = { NjSymbol(name = icon, contentDescription = null, color = colors.text2) },
                )
            }
        }
    }
}

@Composable
private fun AccessLine(title: Int, value: Boolean?, yes: Int, no: Int) {
    val colors = NjMastTheme.colors
    NjRow(
        title = stringResource(title),
        end = stringResource(
            when (value) {
                true -> yes
                false -> no
                null -> R.string.device_check_state_unknown
            },
        ),
        lead = {
            NjSymbol(
                name = if (value == true) "check_circle" else "radio_button_unchecked",
                contentDescription = null,
                color = if (value == true) colors.primary else colors.text3,
            )
        },
    )
}

private val ADDS = listOf(
    Triple("cell_tower", R.string.guide_lsposed_add_filter, R.string.guide_lsposed_add_filter_line),
    Triple("manage_search", R.string.guide_lsposed_add_audit, R.string.guide_lsposed_add_audit_line),
    Triple("alt_route", R.string.guide_lsposed_add_redirect, R.string.guide_lsposed_add_redirect_line),
    Triple("sim_card", R.string.guide_lsposed_add_esim, R.string.guide_lsposed_add_esim_line),
)
