package dev.nightjar.mast.ui.onboarding.check.module

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.R

/**
 * The Install hand-off under the boot module row, with its view model. When the installer reports
 * success, [onInstalled] runs once, so that the device check reads the module state again and the
 * row shows the new state.
 *
 * @param present the row state: true installed, false not installed, null not known.
 */
@Composable
fun BootModuleInstallSlot(
    present: Boolean?,
    onInstalled: () -> Unit,
    viewModel: BootModuleInstallViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val installed = state is ModuleInstallUiState.Installed
    LaunchedEffect(installed) { if (installed) onInstalled() }
    BootModuleInstallAction(
        state = state,
        present = present,
        onInstall = viewModel::install,
        onDismiss = viewModel::dismiss,
    )
}

/** The stateless Install hand-off, for tests and goldens. It shows nothing when the module is installed. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BootModuleInstallAction(
    state: ModuleInstallUiState,
    present: Boolean?,
    onInstall: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (present == true && state !is ModuleInstallUiState.Installed) return
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = NjMastTheme.spacing.s)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        when (state) {
            ModuleInstallUiState.Ready -> NjButton(
                text = stringResource(R.string.device_check_module_install),
                onClick = onInstall,
                style = NjButtonStyle.Tonal,
                icon = "install_mobile",
            )
            ModuleInstallUiState.NotAvailable -> {
                NjButton(
                    text = stringResource(R.string.device_check_module_install),
                    onClick = {},
                    style = NjButtonStyle.Tonal,
                    icon = "install_mobile",
                    enabled = false,
                )
                Text(
                    stringResource(R.string.device_check_module_not_available),
                    style = type.rowSub,
                    color = colors.text2,
                )
            }
            ModuleInstallUiState.Working ->
                Text(stringResource(R.string.device_check_module_working), style = type.rowSub, color = colors.text2)
            is ModuleInstallUiState.Installed -> {
                Text(
                    stringResource(R.string.device_check_module_installed),
                    style = type.rowSub,
                    color = colors.text1,
                )
                if (state.restartNeeded) {
                    Text(
                        stringResource(R.string.device_check_module_restart),
                        style = type.rowSub,
                        color = colors.text2,
                    )
                }
            }
            is ModuleInstallUiState.Failed -> {
                val reason = state.reason
                Text(
                    if (reason == null) {
                        stringResource(R.string.device_check_module_failed)
                    } else {
                        stringResource(R.string.device_check_module_failed_reason, reason)
                    },
                    style = type.rowSub,
                    color = colors.text1,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
                    NjButton(
                        text = stringResource(R.string.device_check_module_try_again),
                        onClick = onInstall,
                        style = NjButtonStyle.Tonal,
                    )
                    NjButton(
                        text = stringResource(R.string.device_check_module_close),
                        onClick = onDismiss,
                        style = NjButtonStyle.Outlined,
                    )
                }
            }
        }
    }
}
