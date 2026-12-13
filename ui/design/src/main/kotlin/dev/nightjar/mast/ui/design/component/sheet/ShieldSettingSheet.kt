package dev.nightjar.mast.ui.design.component.sheet

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.component.protect.ChangeLogEntry
import dev.nightjar.mast.ui.design.component.protect.ShieldDescriptor
import dev.nightjar.mast.ui.design.component.protect.shieldTitle
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** The three values of a shield setting. */
enum class ShieldSetting {
    /** The level decides. */
    LevelDefault,

    /** The shield is on whatever the level is. */
    On,

    /** The shield is off whatever the level is. */
    Off,
}

/** Where a shield setting applies. The caller supplies the labels, for example "All SIMs", "SIM 1". */
@Immutable
data class ShieldScope(val labels: List<String>, val selected: Int)

/**
 * The check that a shield feeds, shown as a row that opens the check.
 *
 * @property icon the lead glyph, for example `check_circle` for a clear check. Null shows no lead.
 */
@Immutable
data class RelatedCheck(val title: String, val line: String?, val onOpen: () -> Unit, val icon: String? = null)

/**
 * The value of a setting now and at stock, shown as two cards side by side.
 *
 * @property now the value now, for example "On".
 * @property nowNote the small note after the value, for example "from level". Null shows none.
 * @property stock the value of the phone before NightJar changed it, for example "Off".
 */
@Immutable
data class ShieldValues(val now: String, val nowNote: String?, val stock: String)

/**
 * The state of the setting on one SIM.
 *
 * @property title the SIM name, for example "SIM 1".
 * @property value the state word, for example "Applied" or "After modem restart".
 * @property detail a second line with the cause, for example why a change failed. Null shows none.
 * @property pending true while the change waits for something. The word then uses the quiet colour.
 */
@Immutable
data class ShieldSimState(val title: String, val value: String, val detail: String? = null, val pending: Boolean = false)

/* Kit sheet-shield geometry: 12 sp `.sub-h` and `.note`, `.lc` rows with 8 dp vertical padding, a 70 dp mono
 * 12 sp time column, 10 dp gap, 13 sp text and 12 sp mono values; 12.5 sp `.cap` and `.cmp .k`, 17 sp `.cmp .val`. */
private val SMALL_TEXT = 12.sp
private val CAPTION_TEXT = 12.5.sp
private val VALUE_TEXT = 17.sp
private val LC_VERTICAL = 8.dp
private val LC_TIME = 70.dp
private val LC_GAP = 10.dp
private val LC_TEXT = 13.sp
private val CARD_GAP = 8.dp
private val NOTE_END_PADDING = 10.dp

/**
 * Sheet of one setting (mockup sheet-setting). Every setting sheet uses this order:
 * - the title (setting name) and one effect line,
 * - the [values]: Now and Stock side by side,
 * - "Per SIM" with the [simStates] and, when a change waits for a modem restart, the [restartLine] with the
 *   Restart modem button ([onRestart]),
 * - "Setting" with the Level default, On and Off group and the [levelDefaultLine] under it,
 * - "Applies to" with the scope group (All SIMs, SIM 1, SIM 2) when [scope] lists more than one,
 * - the [notes], the voice row ([voiceTitle], [voiceImpact]), "Last changes" and the related check, each only
 *   when it has content,
 * - a primary Done button when [onDone] is not null.
 *
 * A setting that is not on this phone gives [unavailableLine]: the sheet then shows that line in place of the
 * values, the per-SIM rows and the controls, so the sheet never offers a setting that cannot apply. When a
 * change of such a setting is still applied ([onTurnOff] is not null), the sheet shows that line, the per-SIM
 * rows and one filled [turnOffLabel] button in place of the setting group: the only change it can take is off.
 *
 * A change applies at once. Nothing here asks for a confirmation. Blank texts hide their parts.
 * [lastChanges] shows at most [MAX_LAST_CHANGES] entries.
 */
@Composable
fun ShieldSettingSheet(
    descriptor: ShieldDescriptor,
    setting: ShieldSetting,
    onSettingChange: (ShieldSetting) -> Unit,
    onDone: (() -> Unit)?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    effect: String = descriptor.line,
    values: ShieldValues? = null,
    simStates: List<ShieldSimState> = emptyList(),
    restartLine: String? = null,
    restartLabel: String? = null,
    onRestart: (() -> Unit)? = null,
    levelDefaultLine: String? = null,
    scope: ShieldScope? = null,
    onScopeChange: (Int) -> Unit = {},
    notes: List<String> = emptyList(),
    unavailableLine: String? = null,
    voiceImpact: String? = null,
    voiceTitle: String? = null,
    lastChanges: List<ChangeLogEntry> = emptyList(),
    relatedCheck: RelatedCheck? = null,
    onOpenChangeLog: (() -> Unit)? = null,
    turnOffLabel: String? = null,
    onTurnOff: (() -> Unit)? = null,
) {
    val title = shieldTitle(descriptor)
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val settings = ShieldSetting.entries
    NjSheetScaffold(paneTitle = title, onDismiss = onDismiss, modifier = modifier) {
        NjSheetTitle(title = title, effect = effect.trim().takeIf { it.isNotEmpty() })
        if (unavailableLine != null) {
            NjGroupedList(items = listOf(unavailableLine), inSheet = true) { line -> NjRow(title = line) }
            if (onTurnOff != null && !turnOffLabel.isNullOrBlank()) {
                if (simStates.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        NjSectionLabel(title = stringResource(R.string.design_protect_shield_per_sim))
                        NjGroupedList(items = simStates, inSheet = true) { state ->
                            NjRow(title = state.title, sub = state.detail?.takeIf { it.isNotBlank() }, end = state.value)
                        }
                    }
                }
                NjButton(text = turnOffLabel, onClick = onTurnOff, modifier = Modifier.fillMaxWidth())
            }
        } else {
            if (values != null) ValueCards(values)
            if (simStates.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    NjSectionLabel(title = stringResource(R.string.design_protect_shield_per_sim))
                    NjGroupedList(items = simStates, inSheet = true) { state ->
                        NjRow(title = state.title, sub = state.detail?.takeIf { it.isNotBlank() }, end = state.value)
                    }
                    if (!restartLine.isNullOrBlank()) RestartNote(restartLine, restartLabel, onRestart)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NjSectionLabel(title = stringResource(R.string.design_protect_shield_setting))
                NjSegmented(
                    segments = settings.map { NjSegment(label = stringResource(it.labelRes())) },
                    selectedIndex = settings.indexOf(setting),
                    onSelect = { index -> settings[index].takeIf { it != setting }?.let(onSettingChange) },
                )
                if (!levelDefaultLine.isNullOrBlank()) {
                    Text(text = levelDefaultLine.trim(), style = type.sub.copy(fontSize = CAPTION_TEXT), color = colors.text3)
                }
            }
            if (scope != null && scope.labels.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    NjSectionLabel(title = stringResource(R.string.design_protect_shield_scope))
                    NjSegmented(
                        segments = scope.labels.map { NjSegment(label = it) },
                        selectedIndex = scope.selected,
                        onSelect = { index -> if (index != scope.selected) onScopeChange(index) },
                    )
                }
            }
        }
        notes.filter { it.isNotBlank() }.forEach { note ->
            Text(text = note.trim(), style = type.sub.copy(fontSize = CAPTION_TEXT), color = colors.text3)
        }
        val voiceRowTitle = voiceTitle?.takeIf { it.isNotBlank() } ?: voiceImpact?.takeIf { it.isNotBlank() }
        if (voiceRowTitle != null) {
            val voiceSub = if (voiceTitle.isNullOrBlank()) null else voiceImpact?.takeIf { it.isNotBlank() }
            NjGroupedList(items = listOf(voiceRowTitle), inSheet = true) { rowTitle ->
                NjRow(title = rowTitle, sub = voiceSub, lead = { NjRowLead(icon = "call") })
            }
        }
        if (lastChanges.isNotEmpty()) {
            Column {
                NjSectionLabel(
                    title = stringResource(R.string.design_protect_shield_last_changes),
                    linkLabel = onOpenChangeLog?.let { stringResource(R.string.design_protect_shield_change_log) },
                    onLink = onOpenChangeLog,
                )
                val shown = lastChanges.take(MAX_LAST_CHANGES)
                shown.forEachIndexed { index, entry -> LastChangeRow(entry, divider = index < shown.lastIndex) }
            }
        }
        if (relatedCheck != null) {
            NjGroupedList(items = listOf(relatedCheck), inSheet = true) { check ->
                NjRow(
                    title = check.title,
                    sub = check.line?.takeIf { it.isNotBlank() },
                    lead = check.icon?.takeIf { it.isNotBlank() }?.let { icon -> { NjRowLead(icon = icon) } },
                    showChevron = true,
                    onClick = check.onOpen,
                )
            }
        }
        if (onDone != null) {
            NjButton(
                text = stringResource(R.string.design_protect_done),
                onClick = onDone,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** Kit `.cmp`: two cards of equal width, Now and Stock, each with a small label over the value. */
@Composable
private fun ValueCards(values: ShieldValues) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CARD_GAP)) {
        ValueCard(label = stringResource(R.string.design_protect_shield_now), value = values.now, note = values.nowNote, modifier = Modifier.weight(1f))
        ValueCard(label = stringResource(R.string.design_protect_shield_stock), value = values.stock, note = null, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun ValueCard(label: String, value: String, note: String?, modifier: Modifier) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    NjCard(modifier = modifier.semantics(mergeDescendants = true) {}, raised = true) {
        Text(text = label, style = type.sub.copy(fontSize = CAPTION_TEXT), color = colors.text3)
        Text(
            text = buildAnnotatedString {
                append(value)
                if (!note.isNullOrBlank()) {
                    withStyle(SpanStyle(fontSize = CAPTION_TEXT, color = colors.text3)) { append("  ${note.trim()}") }
                }
            },
            style = type.body.copy(fontSize = VALUE_TEXT),
            color = colors.text1,
        )
    }
}

/** Kit `.note2`: a line and a compact tonal button on a raised surface. */
@Composable
private fun RestartNote(line: String, label: String?, onRestart: (() -> Unit)?) {
    val colors = NjMastTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.card)
            .background(colors.surface2)
            .padding(start = NjMastTheme.spacing.m, top = NOTE_END_PADDING, end = NOTE_END_PADDING, bottom = NOTE_END_PADDING),
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = line.trim(), style = NjMastTheme.type.sub, color = colors.text2, modifier = Modifier.weight(1f))
        if (onRestart != null && !label.isNullOrBlank()) {
            NjButton(text = label, onClick = onRestart, style = NjButtonStyle.Tonal)
        }
    }
}

/** One kit `.lc` row: mono time, "old → new · scope", and the source as a tag. */
@Composable
private fun LastChangeRow(entry: ChangeLogEntry, divider: Boolean) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val oldValue = entry.oldValue ?: stringResource(R.string.design_kit_no_value)
    val what = buildAnnotatedString {
        withStyle(SpanStyle(fontFamily = type.mono.fontFamily, fontSize = SMALL_TEXT)) {
            append(oldValue)
            append(" → ")
            append(entry.newValue)
        }
        val scope = entry.scope?.trim()?.takeIf { it.isNotEmpty() }
        if (scope != null) append(" · $scope")
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (divider) {
                    Modifier.drawBehind {
                        drawLine(colors.line, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1.dp.toPx())
                    }
                } else {
                    Modifier
                },
            )
            .padding(vertical = LC_VERTICAL)
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(LC_GAP),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = entry.time,
            style = type.mono.copy(fontSize = SMALL_TEXT),
            color = colors.text3,
            maxLines = 1,
            modifier = Modifier.width(LC_TIME),
        )
        Text(text = what, style = type.sub.copy(fontSize = LC_TEXT), color = colors.text1, modifier = Modifier.weight(1f))
        NjTag(text = entry.source)
    }
}

/** Most entries the sheet shows in its last-changes list. */
const val MAX_LAST_CHANGES: Int = 3

private fun ShieldSetting.labelRes(): Int = when (this) {
    ShieldSetting.LevelDefault -> R.string.design_protect_shield_setting_default
    ShieldSetting.On -> R.string.design_protect_shield_value_on
    ShieldSetting.Off -> R.string.design_protect_shield_value_off
}
