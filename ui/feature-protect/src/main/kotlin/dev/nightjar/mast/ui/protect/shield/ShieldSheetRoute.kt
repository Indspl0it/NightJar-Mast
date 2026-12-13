package dev.nightjar.mast.ui.protect.shield

import android.content.Context
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.ui.design.component.sheet.RelatedCheck
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.component.sheet.ShieldScope
import dev.nightjar.mast.ui.design.component.sheet.ShieldSetting
import dev.nightjar.mast.ui.design.component.sheet.ShieldSettingSheet
import dev.nightjar.mast.ui.design.component.sheet.ShieldSimState
import dev.nightjar.mast.ui.design.component.sheet.ShieldValues
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.home.ui.changeLogEntryOf
import dev.nightjar.mast.ui.protect.home.ui.labelRes
import dev.nightjar.mast.ui.protect.home.ui.resolve
import dev.nightjar.mast.ui.protect.home.ui.shieldDescriptor
import dev.nightjar.mast.ui.protect.home.vm.ShieldItem
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey
import dev.nightjar.mast.ui.protect.shield.logs.DetectorLog
import dev.nightjar.mast.ui.protect.shield.logs.DetectorLogSection
import java.time.ZoneId

/** The feature whose own sheet holds the coarse location switch. */
private const val COARSE_LOCATION_FEATURE = "coarse_location"

/**
 * The shield sheet for one feature, opened from Protect, Rules or Health.
 *
 * @param onClose closes the sheet.
 * @param hiddenHome the rules screen that opened this sheet. Its link is not shown.
 */
@Composable
fun ShieldSheetRoute(
    route: Route.ShieldSheet,
    onClose: () -> Unit,
    onOpenHome: (ShieldHome) -> Unit = {},
    onOpenFeature: (String) -> Unit = {},
    onOpenChangeLog: (() -> Unit)? = null,
    hiddenHome: ShieldHome? = null,
    onOpenCheck: (String) -> Unit = {},
    viewModel: ShieldSheetViewModel = hiltViewModel(key = "shield:${route.featureId}:${route.simSlot}"),
) {
    LaunchedEffect(route) { viewModel.show(route.featureId, route.simSlot) }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    when (val current = state) {
        ShieldSheetUiState.Loading -> Unit
        is ShieldSheetUiState.Unknown -> UnknownShieldSheet(onClose)
        is ShieldSheetUiState.NotReadable -> UnknownShieldSheet(onClose, notReadable = true)
        is ShieldSheetUiState.Ready -> ReadyShieldSheet(
            state = current,
            onChoose = viewModel::onChoose,
            onScope = viewModel::onScope,
            onClose = onClose,
            onOpenChangeLog = onOpenChangeLog,
            onOpenHome = onOpenHome,
            hiddenHome = hiddenHome,
            onResume = viewModel::onResume,
            onOpenCheck = onOpenCheck,
            onRestartModem = viewModel::onRestartModem,
            log = {
                DetectorLogSection(
                    featureId = current.featureId,
                    simIndex = route.simSlot,
                    onOpenCoarseLocation = { onOpenFeature(COARSE_LOCATION_FEATURE) },
                )
            },
        )
    }
}

@Composable
private fun UnknownShieldSheet(onClose: () -> Unit, notReadable: Boolean = false) {
    val title = stringResource(if (notReadable) R.string.shield_not_readable_title else R.string.shield_unknown_title)
    NjSheetScaffold(paneTitle = title, onDismiss = onClose) {
        Text(text = title, style = NjMastTheme.type.topTitle, color = NjMastTheme.colors.text1)
        Text(
            text = stringResource(if (notReadable) R.string.shield_not_readable else R.string.shield_unknown),
            style = NjMastTheme.type.body,
            color = NjMastTheme.colors.text2,
        )
        NjButton(text = stringResource(R.string.shield_close), onClick = onClose)
    }
}

/**
 * The stateless sheet for a known feature.
 *
 * A feature that has its one control on a rules screen, and a feature with a detector log, use the extended
 * layout: the value, the link or the log, and Done. Every other feature uses the shield setting sheet: Level
 * default, On or Off, the scope, the voice note, the last changes and Done.
 *
 * @param zone the zone of the times in the last changes.
 */
@Composable
fun ReadyShieldSheet(
    state: ShieldSheetUiState.Ready,
    onChoose: (ShieldChoice) -> Unit,
    onClose: () -> Unit,
    log: @Composable () -> Unit = {},
    onResume: () -> Unit = {},
    onOpenHome: (ShieldHome) -> Unit = {},
    hiddenHome: ShieldHome? = null,
    onScope: (Int?) -> Unit = {},
    onOpenChangeLog: (() -> Unit)? = null,
    zone: ZoneId = ZoneId.systemDefault(),
    onOpenCheck: (String) -> Unit = {},
    onRestartModem: () -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val item = ShieldItem(
        featureId = state.featureId,
        key = state.key,
        title = state.title,
        summary = state.reason,
        icon = state.icon,
        on = state.on,
        availability = state.availability,
        blockedThisWeek = state.blockedThisWeek ?: 0,
    )
    val descriptor = shieldDescriptor(item)
    val extended = state.home != null || DetectorLog.of(state.featureId) != null
    if (extended) {
        ExtendedShieldSheet(descriptor.title, state, onResume, onOpenHome, hiddenHome, onClose, log)
        return
    }
    val noticeText = state.notice?.let { notice -> noticeText(notice) }
    val sims = remember(state.applied, state.simNumbers, state.carriers, state.restartPending) {
        withPendingRestart(context, simStatesOf(context, state.applied, state.simNumbers, state.carriers), state.restartPending)
    }
    val absent = state.availability == ShieldAvailability.NOT_ON_THIS_PHONE
    val hookNotLinked = state.availability == ShieldAvailability.HOOK_NOT_LINKED
    // A shield that takes no change shows one line in place of the control, so the sheet has no dead control.
    val unavailable = when (state.availability) {
        ShieldAvailability.NOT_ON_THIS_PHONE -> stringResource(R.string.shield_not_on_phone)
        ShieldAvailability.NEEDS_LSPOSED -> stringResource(R.string.state_lsposed_needs)
        ShieldAvailability.HOOK_NOT_LINKED -> stringResource(R.string.state_lsposed_hook_not_linked)
        ShieldAvailability.AVAILABLE, ShieldAvailability.NOT_AVAILABLE_YET -> null
    }
    val notes = listOfNotNull(
        // An absent shield says why, from the descriptor line of what the feature cannot do.
        // A shield that is absent but still has a change applied shows only that change and the off button: the
        // limit line of the feature is about how the feature works, and it does not work on this phone.
        context.resolve(state.honestLimit).takeIf { absent && !state.takesOffOnly() },
        stringResource(R.string.state_lsposed_hook_not_linked_reason).takeIf { hookNotLinked },
        // A group setting that is partly on names the parts that do not have their value.
        state.partsNotAtValue.takeIf { it.isNotEmpty() }?.let { parts ->
            stringResource(
                R.string.shield_parts_not_at_value,
                parts.joinToString(", ") { part ->
                    val name = context.resolve(part.title) ?: part.featureId
                    partReasonRes(part.reasonKey)?.let { resources.getString(R.string.shield_part_with_reason, name, resources.getString(it)) }
                        ?: name
                },
            )
        },
        stringResource(R.string.shield_restart_required)
            .takeIf { state.restartRequired && sims.rows.isEmpty() && unavailable == null },
        stringResource(R.string.shield_drift_paused).takeIf { state.paused },
        stringResource(R.string.shield_state_unreadable).takeIf { state.stateUnreadable },
        stringResource(R.string.shield_changes_unreadable).takeIf { state.lastChangesUnreadable },
        stringResource(R.string.shield_applied_unreadable).takeIf { state.appliedUnreadable },
        noticeText,
    )
    val scope = if (state.simNumbers.size > 1) {
        val all = stringResource(R.string.protect_all_sims)
        ShieldScope(
            labels = listOf(all) + state.simNumbers.map { resources.getString(R.string.protect_sim_label, it) },
            selected = state.scopeSim?.let { number -> state.simNumbers.indexOf(number) + 1 } ?: 0,
        )
    } else {
        null
    }
    val voice = state.voiceHold?.let { stringResource(it.textRes()) }
        ?: stringResource(R.string.shield_no_voice_path).takeIf { state.voiceWarning }
    val locale = LocalConfiguration.current.locales[0]
    val titles = descriptor.title
    val entries = remember(state.lastChanges, titles, zone) {
        state.lastChanges.map { changeLogEntryOf(context, it, titles, zone, locale) }
    }
    val levelLine = levelDefaultLineOf(context, state.levelDefaults) { level -> resources.getString(level.nameRes()) }
    val values = ShieldValues(
        now = stringResource(
            when {
                state.on && state.partsNotAtValue.isNotEmpty() -> R.string.protect_value_partial
                state.on -> R.string.protect_value_on
                else -> R.string.protect_value_off
            },
        ),
        nowNote = stringResource(R.string.shield_value_from_level).takeIf { state.choice == ShieldChoice.LEVEL_DEFAULT },
        // The stock value is the one that the journal saved before NightJar changed the setting. It is never guessed.
        stock = when (state.stockKey) {
            "on" -> stringResource(R.string.protect_value_on)
            "off" -> stringResource(R.string.protect_value_off)
            else -> stringResource(R.string.shield_stock_not_saved)
        },
    )
    ShieldSettingSheet(
        descriptor = descriptor,
        setting = state.choice.toDesign(),
        onSettingChange = { onChoose(it.toChoice()) },
        onDone = onClose,
        onDismiss = onClose,
        effect = "",
        values = values,
        simStates = sims.rows,
        restartLine = sims.restartLine,
        restartLabel = stringResource(R.string.shield_restart_modem).takeIf { state.canRestartModem },
        onRestart = onRestartModem.takeIf { state.canRestartModem },
        levelDefaultLine = levelLine,
        scope = scope,
        onScopeChange = { index -> onScope(if (index == 0) null else state.simNumbers.getOrNull(index - 1)) },
        notes = notes,
        unavailableLine = unavailable,
        voiceImpact = voice,
        lastChanges = entries,
        onOpenChangeLog = onOpenChangeLog,
        relatedCheck = state.related?.let { related -> relatedCheckOf(context, related, onOpenCheck) },
        // An absent shield with a change still applied takes off only: one button puts the saved values back.
        turnOffLabel = stringResource(R.string.shield_set_to_off).takeIf { state.takesOffOnly() },
        onTurnOff = { onChoose(ShieldChoice.OFF) }.takeIf { state.takesOffOnly() },
    )
}

/**
 * [states] with the modem restart that a newest change still waits for. A change to On has a live journal row,
 * which already says "After modem restart". A change back to the stock value has no live row, so the sheet adds
 * one row for every SIM, with the restart line and its Restart modem button. A sheet with rows, or with no
 * pending restart, stays as it is.
 */
internal fun withPendingRestart(context: Context, states: ShieldSimStates, restartPending: Boolean): ShieldSimStates {
    if (!restartPending || states.rows.isNotEmpty()) return states
    val all = context.getString(R.string.protect_all_sims)
    return ShieldSimStates(
        rows = listOf(ShieldSimState(title = all, value = context.getString(R.string.shield_sim_after_restart), pending = true)),
        restartLine = context.getString(R.string.shield_restart_line_many, all),
    )
}

/** The one-line text of a note of the sheet. */
@Composable
private fun noticeText(notice: ShieldNotice): String = stringResource(
    when (notice) {
        ShieldNotice.NOT_AVAILABLE_YET -> R.string.shield_not_available
        ShieldNotice.FAILED -> R.string.shield_failed
        ShieldNotice.RESTART_FAILED -> R.string.shield_restart_failed
    },
)

/**
 * The related check row: the family name, "Related check: Secure", "Related check: Suspicious" and the other
 * verdict words, or "Related check: not visible" when the status cannot be read. A tap opens the check.
 */
internal fun relatedCheckOf(context: Context, related: RelatedCheckState, onOpenCheck: (String) -> Unit): RelatedCheck {
    val word = when (related.state) {
        CheckState.CLEAR -> context.getString(R.string.shield_related_secure)
        CheckState.FLAGGED -> context.getString(
            when (related.verdict) {
                Verdict.LIKELY_ATTACK -> R.string.shield_related_threat
                Verdict.WORTH_A_LOOK -> R.string.shield_related_suspicious
                Verdict.INFO, null -> R.string.shield_related_info
            },
        )
        CheckState.NOT_SEEN, null -> context.getString(R.string.shield_related_not_visible)
    }
    return RelatedCheck(
        title = context.getString(related.kind.titleRes()),
        line = context.getString(R.string.shield_related_line, word),
        onOpen = { onOpenCheck(related.kind.key) },
        icon = when (related.state) {
            CheckState.CLEAR -> "check_circle"
            CheckState.FLAGGED -> "flag"
            CheckState.NOT_SEEN, null -> "visibility_off"
        },
    )
}

private fun CheckKind.titleRes(): Int = when (this) {
    CheckKind.ENCRYPTION -> R.string.shield_check_encryption
    CheckKind.NETWORK_TYPE -> R.string.shield_check_network
    CheckKind.IDENTITY_REQUESTS -> R.string.shield_check_identity
    CheckKind.LOCATION_REQUESTS -> R.string.shield_check_location
    CheckKind.CELL_IDENTITY -> R.string.shield_check_cell
    CheckKind.SERVICE -> R.string.shield_check_service
    CheckKind.SIM -> R.string.shield_check_sim
    CheckKind.CALL_FORWARDING -> R.string.shield_check_call_forwarding
    CheckKind.MODEM -> R.string.shield_check_modem
}

@Composable
private fun ExtendedShieldSheet(
    title: String,
    state: ShieldSheetUiState.Ready,
    onResume: () -> Unit,
    onOpenHome: (ShieldHome) -> Unit,
    hiddenHome: ShieldHome?,
    onClose: () -> Unit,
    log: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    NjSheetScaffold(paneTitle = title, onDismiss = onClose) {
        Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
            Text(text = title, style = type.topTitle, color = colors.text1)
            state.home?.takeIf { it != hiddenHome }?.let { home ->
                NjButton(
                    text = stringResource(home.openLabel()),
                    onClick = { onOpenHome(home) },
                    style = NjButtonStyle.Outlined,
                    icon = "tune",
                )
            }
            if (state.paused) {
                Text(text = stringResource(R.string.shield_drift_paused), style = type.body, color = colors.text1)
                NjButton(
                    text = stringResource(R.string.shield_drift_resume),
                    onClick = onResume,
                    enabled = !state.resuming,
                )
            }
            if (state.voiceWarning) {
                Text(text = stringResource(R.string.shield_no_voice_path), style = type.body, color = colors.text1)
            }
            state.voiceHold?.let { hold ->
                Text(text = stringResource(hold.textRes()), style = type.body, color = colors.text1)
            }
            if (state.restartRequired) NjTag(text = stringResource(R.string.shield_restart_required))
            state.notice?.let { notice -> Text(text = noticeText(notice), style = type.body, color = colors.text1) }
            log()
            NjButton(
                text = stringResource(R.string.shield_done),
                onClick = onClose,
                style = NjButtonStyle.Tonal,
            )
        }
    }
}

internal fun ShieldVoiceHold.textRes(): Int = when (this) {
    ShieldVoiceHold.WAITING_FOR_IMS -> R.string.shield_voice_waiting
    ShieldVoiceHold.IMS_NOT_REGISTERED -> R.string.shield_voice_not_registered
    ShieldVoiceHold.VOLTE_NOT_AVAILABLE -> R.string.shield_voice_volte_unavailable
    ShieldVoiceHold.VOLTE_OFF_BY_USER -> R.string.shield_voice_volte_off_by_user
    ShieldVoiceHold.CALL_ACTIVE -> R.string.shield_voice_call_active
}

private fun ShieldChoice.toDesign(): ShieldSetting = when (this) {
    ShieldChoice.LEVEL_DEFAULT -> ShieldSetting.LevelDefault
    ShieldChoice.ON -> ShieldSetting.On
    ShieldChoice.OFF -> ShieldSetting.Off
}

private fun ShieldSetting.toChoice(): ShieldChoice = when (this) {
    ShieldSetting.LevelDefault -> ShieldChoice.LEVEL_DEFAULT
    ShieldSetting.On -> ShieldChoice.ON
    ShieldSetting.Off -> ShieldChoice.OFF
}

private fun Level.nameRes(): Int = when (this) {
    Level.WATCH -> R.string.lockdown_level_watch
    Level.GUARD -> R.string.lockdown_level_guard
    Level.LOCKDOWN -> R.string.lockdown_level_lockdown
}

private fun ShieldHome.openLabel(): Int = when (this) {
    ShieldHome.ATTACK_RULES -> R.string.shield_open_attack_rules
    ShieldHome.WIFI_RULES -> R.string.shield_open_wifi_rules
    ShieldHome.MODEM_RULES -> R.string.shield_open_modem_rules
}

/** The short reason text of a part [reasonKey], or null when the key is unknown or absent. */
internal fun partReasonRes(reasonKey: String?): Int? = when (reasonKey) {
    "policy_shields_reason_availability_unknown" -> R.string.shield_part_reason_availability_unknown
    "policy_shields_reason_install_level" -> R.string.shield_part_reason_install_level
    "policy_shields_reason_not_ready" -> R.string.shield_part_reason_not_ready
    "policy_shields_reason_unknown_feature" -> R.string.shield_part_reason_unknown_feature
    "failed" -> R.string.shield_part_reason_failed
    else -> null
}
