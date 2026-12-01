package dev.nightjar.mast.ui.onboarding.check

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.onboarding.check.model.CheckRowKind
import dev.nightjar.mast.ui.onboarding.common.OnboardingFrame
import dev.nightjar.mast.ui.onboarding.common.StepTitle
import androidx.compose.foundation.layout.Box
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjDisclosure
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.R
import dev.nightjar.mast.ui.onboarding.check.model.AddonKind
import dev.nightjar.mast.ui.onboarding.check.model.CheckHeadline
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckUiState
import dev.nightjar.mast.ui.onboarding.check.model.PermissionStates
import dev.nightjar.mast.ui.onboarding.check.model.RowAction
import dev.nightjar.mast.ui.onboarding.check.model.CheckRow
import dev.nightjar.mast.ui.onboarding.check.model.RowState
import dev.nightjar.mast.ui.onboarding.check.model.ShareText
import dev.nightjar.mast.ui.onboarding.check.model.ShareWords
import dev.nightjar.mast.ui.onboarding.check.module.BootModuleInstallSlot
import dev.nightjar.mast.ui.onboarding.check.module.BootModuleInstallViewModel
import dev.nightjar.mast.ui.onboarding.check.module.ModuleInstallUiState
import dev.nightjar.mast.ui.onboarding.check.ui.AddonRowItem
import dev.nightjar.mast.ui.onboarding.check.ui.CheckRowItem

/**
 * The device check screen (step 2 of 3). It reads the permissions again each time it resumes, and
 * asks for them with the system dialogs.
 *
 * @param onContinue opens the level step. Only possible when the state allows it.
 * @param onBack goes back to Welcome.
 * @param onLsposedGuide opens the LSPosed guide from the add-on row.
 */
@Composable
fun DeviceCheckScreen(
    onContinue: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    animate: Boolean = true,
    onLsposedGuide: () -> Unit = {},
    viewModel: DeviceCheckViewModel = hiltViewModel(),
    installViewModel: BootModuleInstallViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val installState by installViewModel.uiState.collectAsStateWithLifecycle()
    // A request that ended with no permission, and Android that no longer shows the question
    // after it: then the row says "Open settings" and the user decides. The settings never open on
    // their own.
    var notificationsAsked by rememberSaveable { mutableStateOf(false) }
    var locationAsked by rememberSaveable { mutableStateOf(false) }
    val refresh = {
        viewModel.onPermissions(readPermissions(context, notificationsAsked, locationAsked))
    }
    val currentRefresh by rememberUpdatedState(refresh)
    LifecycleResumeEffect(Unit) {
        currentRefresh()
        onPauseOrDispose { }
    }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationsAsked = true
        viewModel.onPermissions(readPermissions(context, notificationsAsked = true, locationAsked = locationAsked))
    }
    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        locationAsked = true
        viewModel.onPermissions(readPermissions(context, notificationsAsked = notificationsAsked, locationAsked = true))
    }
    val words = shareWords()
    val shareTitle = stringResource(R.string.device_check_share_title)
    DeviceCheckContent(
        state = state,
        onBack = onBack,
        onContinue = onContinue,
        onRetry = viewModel::retry,
        onShare = {
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, ShareText.build(state, words))
            context.startActivity(Intent.createChooser(send, shareTitle))
        },
        onAction = { action ->
            when (action) {
                RowAction.GRANT_ROOT -> viewModel.grantRoot()
                RowAction.ALLOW_NOTIFICATIONS -> askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                RowAction.ALLOW_LOCATION -> askLocation.launch(
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                )
                RowAction.OPEN_NOTIFICATION_SETTINGS -> openNotificationSettings(context)
                RowAction.OPEN_APP_SETTINGS -> openAppSettings(context)
            }
        },
        animate = animate,
        modifier = modifier,
        bootInstall = { present ->
            BootModuleInstallSlot(present = present, onInstalled = viewModel::retry, viewModel = installViewModel)
        },
        bootRestartNeeded = (installState as? ModuleInstallUiState.Installed)?.restartNeeded == true,
        onLsposedGuide = onLsposedGuide,
    )
}

/** The activity of [this] context, or null. */
private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Opens the Android settings page of this app, where the user can allow location. */
private fun openAppSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        .setData(Uri.fromParts("package", context.packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No settings screen on this build: the row keeps its button.
    }
}

/** Opens the notification settings of this app. Does nothing when no settings screen answers. */
private fun openNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No settings screen on this build: the row keeps its Allow button.
    }
}

/** The stateless Access step, for tests. */
@Composable
fun DeviceCheckContent(
    state: DeviceCheckUiState,
    onBack: () -> Unit,
    onContinue: () -> Unit,
    onRetry: () -> Unit,
    onShare: () -> Unit,
    onAction: (RowAction) -> Unit,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") animate: Boolean = true,
    bootInstall: (@Composable (present: Boolean?) -> Unit)? = null,
    bootRestartNeeded: Boolean = false,
    onLsposedGuide: () -> Unit = {},
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val spacing = NjMastTheme.spacing
    var stillWorksOpen by rememberSaveable { mutableStateOf(false) }
    val disabledDescription = stringResource(R.string.device_check_continue_disabled)
    OnboardingFrame(
        step = 2,
        ctaText = stringResource(R.string.device_check_continue),
        onCta = onContinue,
        ctaEnabled = state.continueEnabled,
        onBack = onBack,
        modifier = modifier,
        extraAction = {
            NjButton(
                text = stringResource(R.string.device_check_share),
                onClick = onShare,
                style = NjButtonStyle.Text,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    ) {
        StepTitle(
            text = stringResource(R.string.device_check_title),
            lead = stringResource(R.string.device_check_lead),
        )
        Text(
            text = headline(state.headline),
            style = type.sub,
            color = colors.text2,
            modifier = Modifier.fillMaxWidth(),
        )
        when (state.headline) {
            CheckHeadline.Failed -> NjButton(
                text = stringResource(R.string.device_check_try_again),
                onClick = onRetry,
                style = NjButtonStyle.Tonal,
            )
            CheckHeadline.NotAvailable -> Text(
                text = stringResource(R.string.device_check_not_available_note),
                style = type.body,
                color = colors.text2,
            )
            else -> Unit
        }
        if (state.noRootBanner) {
            NjCard {
                Text(
                    text = stringResource(R.string.device_check_no_root_banner),
                    style = type.body,
                    color = colors.text1,
                )
                NjDisclosure(
                    summary = stringResource(R.string.device_check_still_works),
                    expanded = stillWorksOpen,
                    onExpandedChange = { stillWorksOpen = it },
                ) {
                    val empty = stringResource(R.string.device_check_still_works_empty)
                    val items = state.stillWorks.ifEmpty { listOf(empty) }
                    items.forEach { Text(it, style = type.rowSub, color = colors.text2) }
                }
            }
        }
        val needed = state.rows.filter {
            it.kind == CheckRowKind.ROOT || it.kind == CheckRowKind.NOTIFICATIONS || it.kind == CheckRowKind.LOCATION
        }
        val phone = state.rows.filter { it !in needed }
        NjSectionLabel(title = stringResource(R.string.device_check_group_needed))
        NjCard(flush = true) {
            needed.forEach { row ->
                CheckRowItem(
                    row = row,
                    onAction = onAction,
                    modifier = if (row.kind == CheckRowKind.ROOT && !state.continueEnabled && state.rootRequired) {
                        Modifier.semantics { contentDescription = disabledDescription }
                    } else {
                        Modifier
                    },
                )
            }
        }
        if (phone.isNotEmpty()) {
            NjSectionLabel(title = stringResource(R.string.device_check_group_phone))
            NjCard(flush = true) { phone.forEach { row -> CheckRowItem(row = row, onAction = onAction) } }
        }
        NjSectionLabel(title = stringResource(R.string.device_check_group_addons))
        NjCard(flush = true) {
            state.addons.forEach { addon ->
                AddonRowItem(
                    row = addon,
                    restartNeeded = addon.kind == AddonKind.BOOT_MODULE && bootRestartNeeded,
                    onGuide = onLsposedGuide,
                )
                // The boot module row hands Install off to the installer.
                if (addon.kind == AddonKind.BOOT_MODULE) {
                    Box(Modifier.padding(horizontal = spacing.l)) { bootInstall?.invoke(addon.present) }
                }
            }
        }
    }
}

@Composable
private fun headline(headline: CheckHeadline): String = when (headline) {
    CheckHeadline.Checking -> stringResource(R.string.device_check_headline_checking)
    CheckHeadline.Failed -> stringResource(R.string.device_check_headline_failed)
    CheckHeadline.NotAvailable -> stringResource(R.string.device_check_headline_not_available)
    is CheckHeadline.Full -> stringResource(R.string.device_check_headline_full, headline.phoneName)
    is CheckHeadline.Partial -> stringResource(R.string.device_check_headline_partial, headline.phoneName)
    is CheckHeadline.Basic -> stringResource(R.string.device_check_headline_basic, headline.phoneName)
}

@Composable
private fun shareWords() = ShareWords(
    phone = stringResource(R.string.device_check_share_phone),
    build = stringResource(R.string.device_check_share_build),
    dataSource = stringResource(R.string.device_check_share_source),
    available = stringResource(R.string.device_check_share_available),
    notAvailable = stringResource(R.string.device_check_share_not_available),
    notChecked = stringResource(R.string.device_check_share_not_checked),
    tierLabel = stringResource(R.string.device_check_share_tier),
)

/**
 * The permission states now. A permission is blocked when it is not granted, the screen asked for
 * it before, and Android no longer shows the question. Before the first request Android also says
 * "no question", so the asked flag is needed.
 */
private fun readPermissions(context: Context, notificationsAsked: Boolean, locationAsked: Boolean): PermissionStates {
    fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    val activity = context.findActivity()
    fun noQuestion(vararg permissions: String) =
        activity != null && permissions.none { activity.shouldShowRequestPermissionRationale(it) }
    val notifications = granted(Manifest.permission.POST_NOTIFICATIONS)
    val location = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
        granted(Manifest.permission.ACCESS_COARSE_LOCATION)
    return PermissionStates(
        notifications = notifications,
        location = location,
        notificationsBlocked = !notifications && notificationsAsked &&
            noQuestion(Manifest.permission.POST_NOTIFICATIONS),
        locationBlocked = !location && locationAsked &&
            noQuestion(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
    )
}
