package dev.nightjar.mast.ui.design.component.protect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.evidence.EventGlyph
import dev.nightjar.mast.ui.design.component.evidence.EventRow
import dev.nightjar.mast.ui.design.component.evidence.IncidentChain
import dev.nightjar.mast.ui.design.component.evidence.IncidentStep
import dev.nightjar.mast.ui.design.component.evidence.IncidentStepKind
import dev.nightjar.mast.ui.design.component.glossary.LegendList
import dev.nightjar.mast.ui.design.component.glossary.LegendTerm
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRowAction
import dev.nightjar.mast.ui.design.component.kit.NjRowStatus
import dev.nightjar.mast.ui.design.component.map.MapSheetHeight
import dev.nightjar.mast.ui.design.component.map.MapSheetScaffold
import dev.nightjar.mast.ui.design.component.map.MapToolbar
import dev.nightjar.mast.ui.design.component.map.MapToolbarItem
import dev.nightjar.mast.ui.design.component.sheet.ShieldScope
import dev.nightjar.mast.ui.design.component.sheet.ShieldSetting
import dev.nightjar.mast.ui.design.component.sheet.ShieldSimState
import dev.nightjar.mast.ui.design.component.sheet.ShieldValues
import dev.nightjar.mast.ui.design.component.sheet.ShieldSettingSheet
import dev.nightjar.mast.ui.design.component.sheet.RelatedCheck
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import androidx.compose.material3.Text

/* Content of the goldens of the new protect, map and evidence components. Synthetic values only. */

@Composable
internal fun GoldenAllowedMatrix() {
    AllowedRadioMatrix(
        rows = listOf(
            RadioMatrixRow(
                label = "SIM 1",
                allowance = mapOf(
                    ChartNetworkType.FiveG to RadioAllowance.Allowed,
                    ChartNetworkType.FourG to RadioAllowance.Allowed,
                    ChartNetworkType.ThreeG to RadioAllowance.Blocked,
                    ChartNetworkType.TwoG to RadioAllowance.Blocked,
                ),
                connected = ChartNetworkType.FiveG,
                locked = true,
                wifiCalling = true,
                wifiCallingText = "Familiar",
            ),
            RadioMatrixRow(
                label = "SIM 2",
                allowance = mapOf(
                    ChartNetworkType.FourG to RadioAllowance.Allowed,
                    ChartNetworkType.TwoG to RadioAllowance.Unknown,
                ),
                connected = ChartNetworkType.FourG,
                wifiCalling = false,
            ),
        ),
    )
}

@Composable
internal fun GoldenAppliedAndLog() {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        NjGroupedList(items = listOf(0, 1, 2)) { index ->
            when (index) {
                0 -> AppliedChangeRow(title = "Block 2G", status = NjRowStatus.Applied, detail = "SIM 1, SIM 2", readBack = "read back 14:02")
                1 -> AppliedChangeRow(
                    title = "Fake-cell barring",
                    status = NjRowStatus.Held,
                    detail = "All SIMs",
                    action = NjRowAction(label = "Restart", onClick = {}, icon = "restart_alt"),
                    actionReason = "Needs a modem restart",
                )
                else -> AppliedChangeRow(title = "Require encryption", status = NjRowStatus.Failed, detail = "All SIMs · write failed")
            }
        }
        Column {
            ShieldCategoryLabel("Network")
            NjGroupedList(items = listOf(0, 1, 2)) { index ->
                when (index) {
                    0 -> ShieldValueRow(ShieldDescriptor("block", "Block 2G", "", emptySet()), "Level default", onOpen = {})
                    1 -> ShieldValueRow(ShieldDescriptor("block", "Avoid untrusted cells", "", emptySet()), "On", onOpen = {}, emphasized = true)
                    else -> ShieldValueRow(
                        ShieldDescriptor("block", "Ignore 2G/3G redirects", "", emptySet()),
                        "Needs LSPosed",
                        onOpen = {},
                        dimmed = true,
                    )
                }
            }
        }
        ChangeLogTimeline(
            entries = listOf(
                ChangeLogEntry("14:02", "2G", "On", "Off", "You", "Read back 14:02"),
                ChangeLogEntry("13:40", "Lockdown", null, "On for 1 hour", "Prevent", null, NjRowStatus.Failed),
                ChangeLogEntry("09:15", "Null cipher block", "Off", "On", "Level default", "Read back 09:15"),
            ),
            oldNotSaved = "Old value not saved",
        )
    }
}

@Composable
internal fun GoldenPinsAndSheet() {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            CellPinShape.entries.forEach { CellPin(shape = it) }
            ClusterPin(count = 7, hasUntrusted = true)
            ClusterPin(count = 3, hasUntrusted = false)
        }
        Box(Modifier.height(220.dp).fillMaxWidth()) {
            MapSheetScaffold(
                height = MapSheetHeight.Half,
                onHeightChange = {},
                map = { Box(Modifier.fillMaxWidth().height(220.dp)) },
                sheet = { Text("12 cells nearby", color = NjMastTheme.colors.text1, modifier = Modifier.fillMaxWidth()) },
            )
            MapToolbar(
                items = listOf(
                    MapToolbarItem("layers", "Layers", {}, selected = true),
                    MapToolbarItem("my_location", "Recenter", {}),
                ),
                modifier = Modifier,
            )
        }
    }
}

@Composable
internal fun GoldenChainEventsLegend() {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        IncidentChain(
            steps = listOf(
                IncidentStep("14:01", "Cell changed to 2G", "SIM 1 left 5G", IncidentStepKind.Event),
                IncidentStep("14:02", "Encryption switched off", "Networks almost never do this", IncidentStepKind.Incident),
                IncidentStep("14:02", "2G blocked", "Read back 14:02", IncidentStepKind.Change),
            ),
        )
        NjGroupedList(items = EventGlyph.entries) { glyph ->
            EventRow(time = "14:02", glyph = glyph, title = glyph.name, sub = "Detail line")
        }
        LegendList(terms = LegendTerm.entries.take(6))
    }
}

@Composable
internal fun GoldenShieldSettingSheet() {
    Box(Modifier.height(760.dp).fillMaxWidth()) {
        ShieldSettingSheet(
            descriptor = ShieldDescriptor(
                icon = "signal_cellular_off",
                title = "Block 2G",
                line = "Removes 2G from the allowed networks. A fake cell uses 2G to remove encryption.",
                touches = setOf(RadioTouch.NetworkType),
            ),
            setting = ShieldSetting.LevelDefault,
            onSettingChange = {},
            onDone = null,
            onDismiss = {},
            scope = ShieldScope(labels = listOf("All SIMs", "SIM 1", "SIM 2"), selected = 0),
            voiceImpact = "VoLTE on for both SIMs.",
            lastChanges = listOf(
                ChangeLogEntry("Sat 21:40", "Block 2G", "Off", "On", "Level", scope = "SIM 1, SIM 2"),
                ChangeLogEntry("Thu 15:03", "Block 2G", "On", "Off", "Attack", scope = "SIM 1"),
                ChangeLogEntry("Thu 14:03", "Block 2G", "Off", "On", "Attack", scope = "SIM 1"),
            ),
            relatedCheck = RelatedCheck(title = "Network type", line = "Related check · clear", onOpen = {}, icon = "check_circle"),
            values = ShieldValues(now = "On", nowNote = "from level", stock = "Off"),
            simStates = listOf(
                ShieldSimState("SIM 1", "Applied"),
                ShieldSimState("SIM 2", "After modem restart", pending = true),
            ),
            restartLine = "SIM 2 applies after a modem restart.",
            restartLabel = "Restart modem",
            onRestart = {},
            levelDefaultLine = "Level default: On at Prevent and Lockdown, Off at Detect.",
            voiceTitle = "Voice keeps working",
            onOpenChangeLog = {},
        )
    }
}

@Composable
internal fun GoldenShieldSettingSheetNotOnThisPhone() {
    Box(Modifier.height(560.dp).fillMaxWidth()) {
        ShieldSettingSheet(
            descriptor = ShieldDescriptor(
                icon = "lock",
                title = "Require encryption",
                line = "Refuses connections without encryption.",
                touches = setOf(RadioTouch.NetworkType),
            ),
            setting = ShieldSetting.LevelDefault,
            onSettingChange = {},
            onDone = {},
            onDismiss = {},
            unavailableLine = "Not on this phone",
        )
    }
}

@Composable
internal fun GoldenShieldSettingSheetFailed() {
    Box(Modifier.height(620.dp).fillMaxWidth()) {
        ShieldSettingSheet(
            descriptor = ShieldDescriptor(
                icon = "signal_cellular_off",
                title = "Retired network types",
                line = "Blocks network types that the carrier no longer operates.",
                touches = setOf(RadioTouch.NetworkType),
            ),
            setting = ShieldSetting.On,
            onSettingChange = {},
            onDone = {},
            onDismiss = {},
            values = ShieldValues(now = "On", nowNote = null, stock = "Off"),
            simStates = listOf(ShieldSimState("SIM 1", "Failed", detail = "Read-back differs")),
            levelDefaultLine = "Level default: On at Prevent and Lockdown, Off at Detect.",
            scope = ShieldScope(labels = listOf("All SIMs", "SIM 1"), selected = 0),
        )
    }
}
