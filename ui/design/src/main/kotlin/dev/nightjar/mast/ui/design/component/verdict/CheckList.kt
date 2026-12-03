package dev.nightjar.mast.ui.design.component.verdict

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTile
import dev.nightjar.mast.ui.design.component.kit.NjTileGrid
import dev.nightjar.mast.ui.design.component.kit.NjTileState

/* Kit check list: 10 dp between the section header and the list. */
private val CHECK_LIST_GAP = 10.dp

/**
 * The checks grid: a section label with an optional [aside] such as "8 of 9 live", then two-column list
 * tiles, one per check. A flagged check comes first with a filled icon, heavier text and a `surface3`
 * fill. A check this phone does not show comes last, dimmed, with "Not visible" as its second line: it is a limit, never
 * a fault. Tapping a tile runs the check's `onClick`. With no checks the grid shows one calm empty line.
 */
@Composable
fun CheckList(
    items: List<CheckItem>,
    modifier: Modifier = Modifier,
    title: String? = null,
    aside: String? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(CHECK_LIST_GAP),
    ) {
        NjSectionLabel(
            title = title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.design_verdict_checks_title),
            aside = aside,
        )
        if (items.isEmpty()) {
            NjEmptyLine(text = stringResource(R.string.design_verdict_checks_empty_title))
        } else {
            val notVisible = stringResource(R.string.design_verdict_check_not_visible_tile)
            NjTileGrid(
                tiles = items.map { item ->
                    NjTile(
                        name = item.title,
                        icon = item.icon ?: item.status.tileIcon(),
                        state = item.status.tileState(),
                        sub = if (item.status == CheckStatus.NotSeen) notVisible else null,
                        onClick = item.onClick,
                    )
                },
            )
        }
    }
}

/** Tile state of a check status. Not seen is dimmed, never flagged. */
internal fun CheckStatus.tileState(): NjTileState = when (this) {
    CheckStatus.Clear -> NjTileState.Clear
    is CheckStatus.Flagged -> NjTileState.Flagged
    CheckStatus.NotSeen -> NjTileState.Dimmed
}

/** Icon of a check tile when the check names none (Status mockups: check_circle, error, radio_button_unchecked). */
internal fun CheckStatus.tileIcon(): String = when (this) {
    CheckStatus.Clear -> "check_circle"
    is CheckStatus.Flagged -> "error"
    CheckStatus.NotSeen -> "radio_button_unchecked"
}

/**
 * One check as a grouped row, for a screen that lists the checks with their full line (the Check
 * detail screen). Put rows in an `NjGroupedList`.
 */
@Composable
fun CheckRow(item: CheckItem, modifier: Modifier = Modifier) {
    CheckRowLayout(item = item, modifier = modifier)
}

@Composable
private fun CheckRowLayout(item: CheckItem, modifier: Modifier = Modifier) {
    val word = stringResource(item.status.wordRes())
    val line = visibleCheckLine(item)
    // The state word already says "Not checked", so a check that is not seen speaks only its reason.
    val spokenLine = when (item.status) {
        CheckStatus.NotSeen -> item.line.ifBlank { stringResource(R.string.design_verdict_check_not_seen_cause) }
        else -> line
    }
    val spoken = spokenLabel(item.title, word, spokenLine)
    val open = item.onClick
    NjRow(
        title = item.title,
        sub = line,
        lead = { NjRowLead(icon = item.status.tileIcon()) },
        showChevron = open != null,
        onClick = open,
        modifier = modifier.spokenGroup(spoken, open),
    )
}

/**
 * Replaces the semantics of a group with one spoken label. When [action] is set the group stays one
 * button, so TalkBack reads the label once and can still open it.
 */
internal fun Modifier.spokenGroup(spoken: String, action: (() -> Unit)?): Modifier =
    clearAndSetSemantics {
        contentDescription = spoken
        if (action != null) {
            role = Role.Button
            onClick(label = null) {
                action()
                true
            }
        }
    }

/** The visible sub line of a check row. A check that is not seen always states it first. */
@Composable
private fun visibleCheckLine(item: CheckItem): String = when (item.status) {
    CheckStatus.NotSeen -> if (item.line.isBlank()) {
        stringResource(R.string.design_verdict_check_not_seen_line)
    } else {
        stringResource(R.string.design_verdict_check_not_seen_reason, item.line.trim())
    }
    else -> item.line
}
