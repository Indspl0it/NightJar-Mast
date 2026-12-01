package dev.nightjar.mast.app.help

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.R
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * The help page list. Each row opens one page in the browser.
 *
 * @param pages The page names to list, in order. Empty shows no rows.
 * @param onOpen Opens a page. Returns false when no app can open it, and the screen then says so.
 * @param onClose Called when the user goes back.
 */
@Composable
fun HelpScreen(
    pages: List<String>,
    onOpen: (String) -> Boolean,
    onClose: () -> Unit,
) {
    var failed by rememberSaveable { mutableStateOf(false) }
    val colors = NjMastTheme.colors
    val spacing = NjMastTheme.spacing
    Column(Modifier.fillMaxSize().background(colors.bg).safeDrawingPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(end = spacing.m)) {
            IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                NjSymbol(name = "arrow_back", contentDescription = stringResource(R.string.help_back), color = colors.text1)
            }
            Text(
                text = stringResource(R.string.help_title),
                style = NjMastTheme.type.topTitle,
                color = colors.text1,
                modifier = Modifier.semantics { heading() },
            )
        }
        Text(
            text = stringResource(R.string.help_browser_note),
            style = NjMastTheme.type.body,
            color = colors.text2,
            modifier = Modifier.padding(horizontal = spacing.l, vertical = spacing.s),
        )
        if (failed) {
            Text(
                text = stringResource(R.string.help_no_browser),
                style = NjMastTheme.type.body,
                color = colors.text1,
                modifier = Modifier.padding(horizontal = spacing.l, vertical = spacing.s),
            )
        }
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            items(pages, key = { it }) { page ->
                val title = pageTitle(page)
                if (title != null) {
                    NjRow(
                        title = stringResource(title),
                        lead = { NjRowLead(icon = "menu_book") },
                        showChevron = true,
                        onClick = { failed = !onOpen(page) },
                    )
                }
            }
        }
    }
}

/** The title resource of [page], or null for a name with no title. */
@StringRes
internal fun pageTitle(page: String): Int? = when (page) {
    "install" -> R.string.help_page_install
    "first-run" -> R.string.help_page_first_run
    "status" -> R.string.help_page_status
    "incidents" -> R.string.help_page_incidents
    "protect" -> R.string.help_page_protect
    "lockdown" -> R.string.help_page_lockdown
    "safety" -> R.string.help_page_safety
    "export" -> R.string.help_page_export
    "privacy" -> R.string.help_page_privacy
    "self-tests" -> R.string.help_page_self_tests
    "troubleshooting" -> R.string.help_page_troubleshooting
    "glossary" -> R.string.help_page_glossary
    HelpPages.COMPAT_MATRIX -> R.string.help_page_compat_matrix
    else -> null
}
