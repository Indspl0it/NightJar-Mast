package dev.nightjar.mast.ui.protect.home.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.protect.ShieldCategoryLabel
import dev.nightjar.mast.ui.design.component.protect.ShieldDescriptor
import dev.nightjar.mast.ui.design.component.protect.ShieldValueRow
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackup
import dev.nightjar.mast.ui.protect.rules.modem.ModemRuleItem
import dev.nightjar.mast.ui.protect.rules.modem.ModemRuleValue
import dev.nightjar.mast.ui.protect.rules.modem.ModemRulesUiState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One row of the modem settings group. */
private sealed interface ModemRow {
    data object Backup : ModemRow

    data class Rule(val item: ModemRuleItem) : ModemRow
}

/**
 * The modem settings group on Protect: the backup row (newest backup time and its partitions) with its two buttons, then one row for each modem
 * setting. A setting row shows the value that the phone holds now and opens the shield sheet. Nothing
 * here writes to the modem: the sheet does, through the policy engine.
 *
 * @param onBackUpNow opens the backup flow and starts a backup.
 * @param onCopy opens the backup flow and copies the newest backup to the Download folder.
 * @param onOpenShield opens the shield sheet of a setting.
 * @param zone the zone of the backup time.
 */
@Composable
fun ModemSettingsGroup(
    state: ModemRulesUiState,
    onBackUpNow: () -> Unit,
    onCopy: () -> Unit,
    onOpenShield: (String) -> Unit,
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    Column(modifier = modifier) {
        ShieldCategoryLabel(text = stringResource(R.string.protect_cat_modem))
        val rules = (state.hardening + state.moreShields).distinctBy { it.featureId }
        if (state.loading && rules.isEmpty()) {
            NjEmptyLine(text = stringResource(R.string.protect_modem_loading), icon = "memory")
            return@Column
        }
        val rows = listOf<ModemRow>(ModemRow.Backup) + rules.map { ModemRow.Rule(it) }
        val context = LocalContext.current
        NjGroupedList(items = rows) { row ->
            when (row) {
                ModemRow.Backup -> BackupRow(state.backup, onBackUpNow, onCopy, zone)
                is ModemRow.Rule -> {
                    val item = row.item
                    ShieldValueRow(
                        descriptor = ShieldDescriptor(
                            icon = "memory",
                            title = context.resolve(item.title) ?: item.featureId,
                            line = "",
                            touches = emptySet(),
                        ),
                        value = stringResource(modemValueRes(item)),
                        onOpen = { onOpenShield(item.featureId) },
                        emphasized = item.availability == ShieldAvailability.AVAILABLE &&
                            (item.current == ModemRuleValue.ON || item.current == ModemRuleValue.OFF),
                        dimmed = item.availability != ShieldAvailability.AVAILABLE,
                    )
                }
            }
        }
    }
}

@Composable
private fun BackupRow(backup: ModemBackup, onBackUpNow: () -> Unit, onCopy: () -> Unit, zone: ZoneId) {
    val line = when (backup) {
        ModemBackup.NotAvailable, ModemBackup.Unknown -> stringResource(R.string.protect_backup_unknown)
        ModemBackup.None -> stringResource(R.string.protect_backup_none)
        is ModemBackup.Present -> listOfNotNull(
            stringResource(
                R.string.protect_backup_last,
                BACKUP_FORMAT.withZone(zone).format(Instant.ofEpochMilli(backup.latestMs)),
            ),
            backupPartitionsLine(backup),
        ).joinToString(" · ")
    }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
        NjRow(
            title = stringResource(R.string.protect_backup_title),
            sub = line,
            lead = { NjRowLead("save") },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = BUTTONS_START, end = BUTTONS_END, bottom = BUTTONS_BOTTOM),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NjButton(
                text = stringResource(R.string.protect_backup_now),
                onClick = onBackUpNow,
                style = NjButtonStyle.Tonal,
                compact = true,
                enabled = backup != ModemBackup.NotAvailable,
            )
            NjButton(
                text = stringResource(R.string.protect_backup_copy),
                onClick = onCopy,
                style = NjButtonStyle.Outlined,
                compact = true,
                enabled = backup is ModemBackup.Present,
            )
        }
    }
}

/**
 * The text at the end of a modem setting row. A setting that cannot work says why. Otherwise the row
 * says what the phone holds now. A value that NightJar cannot read says "Not visible": that is neutral.
 */
internal fun modemValueRes(item: ModemRuleItem): Int = when (item.availability) {
    ShieldAvailability.NEEDS_LSPOSED -> R.string.state_lsposed_needs
    ShieldAvailability.NOT_ON_THIS_PHONE -> R.string.protect_shield_not_on_phone
    ShieldAvailability.NOT_AVAILABLE_YET -> R.string.protect_value_not_visible
    ShieldAvailability.HOOK_NOT_LINKED -> R.string.state_lsposed_hook_not_linked
    ShieldAvailability.AVAILABLE -> when (item.current) {
        ModemRuleValue.ON -> R.string.protect_value_on
        ModemRuleValue.OFF -> R.string.protect_value_off
        ModemRuleValue.CUSTOM -> R.string.protect_value_custom
        ModemRuleValue.PARTIAL -> R.string.protect_value_partial
        ModemRuleValue.UNKNOWN -> R.string.protect_value_not_visible
    }
}

private val BACKUP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM HH:mm", Locale.getDefault())
private val BUTTONS_START = 46.dp
private val BUTTONS_END = 12.dp
private val BUTTONS_BOTTOM = 12.dp
