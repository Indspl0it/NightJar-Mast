package dev.nightjar.mast.ui.design.component.glossary

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.util.Locale

/**
 * The 3GPP terms that the Evidence and Tower screens use, each with its short form, its full name
 * and a plain definition. All three come from `strings_glossary.xml`.
 */
enum class GlossaryEntry(
    @StringRes internal val term: Int,
    @StringRes internal val fullName: Int,
    @StringRes internal val definition: Int,
) {
    RRC(R.string.design_glossary_rrc, R.string.design_glossary_rrc_name, R.string.design_glossary_rrc_text),
    NAS(R.string.design_glossary_nas, R.string.design_glossary_nas_name, R.string.design_glossary_nas_text),
    PLMN(R.string.design_glossary_plmn, R.string.design_glossary_plmn_name, R.string.design_glossary_plmn_text),
    MCC(R.string.design_glossary_mcc, R.string.design_glossary_mcc_name, R.string.design_glossary_mcc_text),
    MNC(R.string.design_glossary_mnc, R.string.design_glossary_mnc_name, R.string.design_glossary_mnc_text),
    TAC(R.string.design_glossary_tac, R.string.design_glossary_tac_name, R.string.design_glossary_tac_text),
    LAC(R.string.design_glossary_lac, R.string.design_glossary_lac_name, R.string.design_glossary_lac_text),
    ARFCN(R.string.design_glossary_arfcn, R.string.design_glossary_arfcn_name, R.string.design_glossary_arfcn_text),
    PCI(R.string.design_glossary_pci, R.string.design_glossary_pci_name, R.string.design_glossary_pci_text),
    BSIC(R.string.design_glossary_bsic, R.string.design_glossary_bsic_name, R.string.design_glossary_bsic_text),
    TA(R.string.design_glossary_ta, R.string.design_glossary_ta_name, R.string.design_glossary_ta_text),
    EEA0(R.string.design_glossary_eea0, R.string.design_glossary_eea0_name, R.string.design_glossary_eea0_text),
    EEA1(R.string.design_glossary_eea1, R.string.design_glossary_eea1_name, R.string.design_glossary_eea1_text),
    EEA2(R.string.design_glossary_eea2, R.string.design_glossary_eea2_name, R.string.design_glossary_eea2_text),
    EEA3(R.string.design_glossary_eea3, R.string.design_glossary_eea3_name, R.string.design_glossary_eea3_text),
    A5(R.string.design_glossary_a5, R.string.design_glossary_a5_name, R.string.design_glossary_a5_text),
    SC0(R.string.design_glossary_sc0, R.string.design_glossary_sc0_name, R.string.design_glossary_sc0_text),
    SUCI(R.string.design_glossary_suci, R.string.design_glossary_suci_name, R.string.design_glossary_suci_text),
    IMSI(R.string.design_glossary_imsi, R.string.design_glossary_imsi_name, R.string.design_glossary_imsi_text),
    IMEI(R.string.design_glossary_imei, R.string.design_glossary_imei_name, R.string.design_glossary_imei_text),
    ;

    companion object {
        /**
         * The entry whose short form is [text], ignoring case, spaces and a cipher suffix: `rrc`,
         * ` EEA2 `, `A5/1` and `SC = 0` all match. Null when no entry matches, so the screen shows
         * plain text.
         */
        fun lookup(text: String): GlossaryEntry? {
            val key = text.uppercase(Locale.ROOT).filter { !it.isWhitespace() }
            if (key.isEmpty()) return null
            if (key == "A5" || key.startsWith("A5/")) return A5
            if (key == "SC=0") return SC0
            return entries.firstOrNull { it.name == key }
        }
    }
}

/**
 * Words of the NightJar interface that the Guide legend lists, each with one plain sentence. The set
 * follows the glossary: verdicts, monitoring states, "Not visible", cell trust, cell,
 * change states and access parts. The retired words (Blind, Degraded, Unknown on this phone, Alert pin)
 * are not here.
 */
enum class LegendTerm(@StringRes internal val term: Int, @StringRes internal val definition: Int) {
    AllClear(R.string.design_legend_all_clear, R.string.design_legend_all_clear_text),
    WorthALook(R.string.design_legend_worth_a_look, R.string.design_legend_worth_a_look_text),
    LikelyAttack(R.string.design_legend_likely_attack, R.string.design_legend_likely_attack_text),
    Note(R.string.design_legend_note, R.string.design_legend_note_text),
    Live(R.string.design_legend_live, R.string.design_legend_live_text),
    Limited(R.string.design_legend_limited, R.string.design_legend_limited_text),
    NotWatching(R.string.design_legend_not_watching, R.string.design_legend_not_watching_text),
    Starting(R.string.design_legend_starting, R.string.design_legend_starting_text),
    NotVisible(R.string.design_legend_not_visible, R.string.design_legend_not_visible_text),
    Trusted(R.string.design_legend_trusted, R.string.design_legend_trusted_text),
    Known(R.string.design_legend_known, R.string.design_legend_known_text),
    New(R.string.design_legend_new, R.string.design_legend_new_text),
    Untrusted(R.string.design_legend_untrusted, R.string.design_legend_untrusted_text),
    Cell(R.string.design_legend_cell, R.string.design_legend_cell_text),
    Applied(R.string.design_legend_applied, R.string.design_legend_applied_text),
    Held(R.string.design_legend_held, R.string.design_legend_held_text),
    Failed(R.string.design_legend_failed, R.string.design_legend_failed_text),
    Paused(R.string.design_legend_paused, R.string.design_legend_paused_text),
    Off(R.string.design_legend_off, R.string.design_legend_off_text),
    Root(R.string.design_legend_root, R.string.design_legend_root_text),
    BootModule(R.string.design_legend_boot_module, R.string.design_legend_boot_module_text),
    LSPosed(R.string.design_legend_lsposed, R.string.design_legend_lsposed_text),
}

/**
 * The legend of the interface words as grouped rows: the term and its sentence. Put it on the Guide
 * screen. The terms follow [LegendTerm] order. [terms] limits the list, for a legend of one screen.
 */
@Composable
fun LegendList(
    modifier: Modifier = Modifier,
    terms: List<LegendTerm> = LegendTerm.entries,
) {
    NjGroupedList(items = terms, modifier = modifier) { entry ->
        LegendRow(term = stringResource(entry.term), definition = stringResource(entry.definition))
    }
}

/* Kit `.row.l` of the Legend guide: 46 dp minimum, 13.5 sp title, 13 sp `text2` sub, 14 / 12 dp sides,
 * 10 dp vertical padding. */
private val LEGEND_ROW_MIN = 46.dp
private val LEGEND_TITLE = 13.5.sp

@Composable
private fun LegendRow(term: String, definition: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = LEGEND_ROW_MIN)
            .padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp)
            .semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = term,
            style = NjMastTheme.type.rowTitle.copy(fontSize = LEGEND_TITLE),
            color = NjMastTheme.colors.text1,
        )
        if (definition.isNotBlank()) {
            Text(text = definition, style = NjMastTheme.type.rowSub, color = NjMastTheme.colors.text2)
        }
    }
}

/** Test tag of the glossary sheet. */
const val GLOSSARY_SHEET_TAG: String = "glossary_sheet"

/**
 * An inline glossary term: the short form of [term], or [text] when given, underlined in `text1`.
 * A tap opens a small sheet with the full name and the plain definition. The tap area is at least
 * 48 dp. TalkBack reads the term as a button with the action "Show the meaning".
 *
 * The open state survives a configuration change.
 */
@Composable
fun GlossaryTerm(
    term: GlossaryEntry,
    modifier: Modifier = Modifier,
    text: String? = null,
) {
    var open by rememberSaveable(term) { mutableStateOf(false) }
    val label = text?.trim()?.takeIf { it.isNotEmpty() } ?: stringResource(term.term)
    // The click node comes before the size floor, so the button itself (its semantics bounds and
    // its tap area) is at least 48 dp. A size floor in front of the click node only pads the
    // layout, and the button stays as small as the text.
    val target = NjMastTheme.sizes.iconButton
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.design_glossary_show_meaning),
                onClick = { open = true },
            )
            .sizeIn(minWidth = target, minHeight = target),
    ) {
        Text(
            text = label,
            style = NjMastTheme.type.body.copy(textDecoration = TextDecoration.Underline),
            color = NjMastTheme.colors.text1,
        )
    }
    if (open) {
        GlossarySheet(term = term, onDismiss = { open = false })
    }
}

/**
 * The glossary sheet for [term]: the short form as a heading, the full name, the plain definition
 * and a Close button. It shows in its own window above the screen, so a term inside a row can open
 * it. The system back gesture, a tap on the scrim and Close call [onDismiss].
 */
@Composable
fun GlossarySheet(term: GlossaryEntry, onDismiss: () -> Unit) {
    val short = stringResource(term.term)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // The kit sheet draws its own scrim, so the dialog window must not dim the screen again.
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect { window?.setDimAmount(0f) }
        NjSheetScaffold(
            paneTitle = stringResource(R.string.design_glossary_sheet_title, short),
            onDismiss = onDismiss,
            modifier = Modifier.testTag(GLOSSARY_SHEET_TAG),
        ) {
            NjSheetTitle(title = short, effect = stringResource(term.fullName))
            Text(
                text = stringResource(term.definition),
                style = NjMastTheme.type.body,
                color = NjMastTheme.colors.text1,
            )
            NjButton(
                text = stringResource(R.string.design_kit_close),
                onClick = onDismiss,
                style = NjButtonStyle.Tonal,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
