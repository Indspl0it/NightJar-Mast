package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/*
 * Sample content of the kit for the TalkBack tests. It mirrors the debug previews, but lives in the
 * test source set so that the unit tests of every build type compile. Labels that the kit owns
 * come from strings_kit.xml. The other text is test fixture text with synthetic values only.
 */

internal val sampleNavItems: List<NjNavItem> = listOf(
    NjNavItem(label = "Status", icon = "shield"),
    NjNavItem(label = "Timeline", icon = "timeline", unread = 3),
    NjNavItem(label = "Map", icon = "map"),
    NjNavItem(label = "Protect", icon = "shield_lock"),
    NjNavItem(label = "Research", icon = "science"),
)

@Composable
internal fun SampleTopBars() {
    Column {
        NjTopBar(title = "Evidence", onBack = {})
        NjTopBar(
            title = "NightJar",
            brandMark = { NjNetTypeChip(type = ChartNetworkType.FourG) },
            actions = listOf(
                NjTopBarAction(icon = "share", contentDescription = "Share", onClick = {}),
                NjTopBarAction(icon = "settings", contentDescription = "Settings", onClick = {}),
            ),
        )
    }
}

@Composable
internal fun SampleNavBar() {
    NjNavBar(items = sampleNavItems, selectedIndex = 0, onSelect = {})
}

@Composable
internal fun SampleRows() {
    NjGroupedList(items = listOf(0, 1, 2)) { index ->
        when (index) {
            0 -> NjRow(
                title = "Network type",
                sub = "4G since 09:12",
                lead = { NjRowLead(icon = "cell_tower") },
                end = "Now",
                showChevron = true,
                onClick = {},
            )
            1 -> NjRow(title = "Encryption", sub = "On for all calls and data", showChevron = true, onClick = {})
            else -> NjRow(title = "Test network 001-01", end = "SIM 1")
        }
    }
}

@Composable
internal fun SampleSectionAndCard() {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSection(title = "Checks", linkLabel = "See all", onLink = {})
        NjCard {
            Text(text = "Card on surface 1", style = NjMastTheme.type.cardTitle, color = NjMastTheme.colors.text1)
        }
        NjCard(raised = true) {
            Text(text = "Raised card on surface 2", style = NjMastTheme.type.cardTitle, color = NjMastTheme.colors.text1)
        }
    }
}

@Composable
internal fun SampleSegmentedAndChips() {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
        NjSegmented(
            segments = listOf(NjSegment("Detect"), NjSegment("Prevent"), NjSegment("Lockdown")),
            selectedIndex = 1,
            onSelect = {},
        )
        NjChipRow(
            chips = listOf(
                NjChipItem("1 hour", selected = false),
                NjChipItem("8 hours", selected = true),
                NjChipItem("Until off", selected = false),
            ),
            onChipClick = {},
        )
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun SampleTags() {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        NjTag(text = "Learning")
        NjTag(text = "Threat", emphasis = true)
        ChartNetworkType.entries.forEach { NjNetTypeChip(type = it) }
        NjNetTypeChip(type = null)
    }
}

@Composable
internal fun SampleButtonsAndSwitches() {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
        NjButton(text = "Lock down", onClick = {}, style = NjButtonStyle.Primary)
        Row(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
            NjButton(text = "Mark untrusted", onClick = {}, style = NjButtonStyle.Outlined, modifier = Modifier.weight(1f))
            NjButton(text = "Restore everything", onClick = {}, style = NjButtonStyle.Tonal, modifier = Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.l)) {
            NjSwitch(checked = false, onCheckedChange = {}, contentDescription = "Block 2G")
            NjSwitch(checked = true, onCheckedChange = {}, contentDescription = "Block 2G")
            NjSwitch(checked = true, onCheckedChange = {}, enabled = false, contentDescription = "Block 2G")
        }
    }
}

@Composable
internal fun SampleDisclosure(expanded: Boolean) {
    NjDisclosure(summary = "3 more checks", expanded = expanded, onExpandedChange = {}) {
        Text(text = "Cell identity", style = NjMastTheme.type.body, color = NjMastTheme.colors.text2)
    }
}

@Composable
internal fun SampleSheet() {
    Box(modifier = Modifier.height(SAMPLE_SHEET_HEIGHT)) {
        NjSheetScaffold(paneTitle = "Lock down SIM 1", onDismiss = {}) {
            Text(text = "Lock down SIM 1", style = NjMastTheme.type.topTitle, color = NjMastTheme.colors.text1)
            NjButton(text = "Lock down", onClick = {})
            NjButton(text = stringResource(R.string.design_kit_close), onClick = {}, style = NjButtonStyle.Outlined)
        }
    }
}

private val SAMPLE_SHEET_HEIGHT = 420.dp

@Composable
internal fun SampleData() {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.l)) {
        NjMonoGrid(
            entries = listOf(
                NjMonoEntry("PLMN", "001-01"),
                NjMonoEntry("Cipher", "EEA2"),
                NjMonoEntry("Band", ""),
            ),
        )
    }
}

/** Fixed snackbar content, so tests show a snackbar without a running host. */
private class SampleSnackbarData(text: String, action: String) : SnackbarData {
    override val visuals: SnackbarVisuals = object : SnackbarVisuals {
        override val message: String = text
        override val actionLabel: String = action
        override val withDismissAction: Boolean = false
        override val duration: SnackbarDuration = SnackbarDuration.Long
    }

    override fun performAction() = Unit

    override fun dismiss() = Unit
}

@Composable
internal fun SampleSnackbar() {
    NjSnackbar(SampleSnackbarData(text = "Link opened in Status", action = "Show"))
}
