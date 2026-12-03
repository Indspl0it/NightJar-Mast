package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/*
 * Content of the goldens of the new kit components. Text is fixture text with synthetic values only.
 */

@Composable
internal fun GoldenHeaderCards() {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        NjHeaderCard(
            title = "Secure",
            icon = "verified_user",
            tone = NjBadgeTone.Ok,
            subLines = listOf("2 SIMs · 9 checks live"),
        )
        NjHeaderCard(
            title = "Suspicious",
            icon = "shield",
            tone = NjBadgeTone.Mid,
            subLines = listOf("SIM 2 · New cell 50117"),
            actionLabel = "Open",
            onAction = {},
        )
        NjHeaderCard(
            title = "Threat",
            icon = "gpp_maybe",
            tone = NjBadgeTone.Hi,
            subLines = listOf("SIM 1 · Encryption off", "14:01–14:05 · Ended"),
        )
        NjHeaderCard(
            title = "Starting",
            icon = "hourglass_top",
            tone = NjBadgeTone.Neutral,
            subLines = listOf("Bridge: connecting"),
            trailing = { NjSwitch(checked = true, onCheckedChange = {}) },
        )
    }
}

@Composable
internal fun GoldenBannerLimitEmpty() {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        NjSectionLabel(title = "Checks", aside = "8 of 9 live")
        NjSectionLabel(title = "Last 7 days", linkLabel = "Timeline", onLink = {})
        NjBanner(
            text = "Call on SIM 1",
            sub = "No changes during a call. Monitoring runs.",
            icon = "call",
            iconAction = NjBannerIconAction(icon = "expand_less", contentDescription = "Fold", onClick = {}),
        )
        NjBanner(text = "Call on SIM 1", icon = "call", compact = true)
        NjBanner(
            text = "Lockdown on until 15:16",
            sub = "7 applied · 1 held · 1 failed",
            icon = "lock",
            actionLabel = "End",
            onAction = {},
        )
        NjEmptyLine(text = "No incidents · 7 days", icon = "check_circle")
        NjLimitLine(text = "Limits: network-side signalling not visible.")
    }
}

@Composable
internal fun GoldenTileGrid() {
    NjTileGrid(
        tiles = listOf(
            NjTile(name = "Encryption", icon = "lock"),
            NjTile(name = "Network type", icon = "signal_cellular_alt", state = NjTileState.Flagged),
            NjTile(name = "Identity requests", icon = "fingerprint"),
            NjTile(name = "Location requests", icon = "location_on", state = NjTileState.Dimmed, sub = "Not visible"),
            NjTile(name = "Cell identity", icon = "cell_tower"),
            NjTile(name = "Service", icon = "sim_card"),
            NjTile(name = "Modem", icon = "memory", state = NjTileState.Dimmed, sub = "Not visible"),
        ),
    )
}

@Composable
internal fun GoldenKeyValueCodeField() {
    var name by remember { mutableStateOf("Home") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        NjKeyValueGroup(
            rows = listOf(
                NjKeyValue("Carrier", "Test network 001-01"),
                NjKeyValue("Band", "B3 · 1800 MHz"),
                NjKeyValue("Cell id", "0x1A2B3C", code = true),
                NjKeyValue("Tracking area", null),
            ),
        )
        NjField(value = name, onValueChange = { name = it }, label = "Place name", supporting = "Shown on the map.")
        NjField(
            value = "",
            onValueChange = {},
            label = "NV item (hex)",
            placeholder = "00 00",
            supporting = "Use pairs of hex digits.",
            error = true,
            mono = true,
        )
    }
}

@Composable
internal fun GoldenStepper() {
    NjStepper(
        steps = listOf(
            NjStep(title = "Root", detail = "Reads the modem and applies changes.", done = true, status = "Granted"),
            NjStep(title = "Boot module", detail = "Monitors from power-on.", done = true, status = "Installed"),
            NjStep(
                title = "LSPosed",
                detail = "Adds the fake 2G cell filter result and the radio call audit.",
                status = "Not active",
                actionLabel = "Install guide",
                onAction = {},
                actionIcon = "menu_book",
            ),
        ),
        modifier = Modifier,
    )
}

@Composable
internal fun GoldenStatusRows() {
    NjGroupedList(items = listOf(0, 1, 2, 3, 4)) { index ->
        when (index) {
            0 -> NjRow(title = "2G off", sub = "Read back 14:02", status = NjRowStatus.Applied)
            1 -> NjRow(title = "Null cipher block", sub = "Waits until the call ends", status = NjRowStatus.Held)
            2 -> NjRow(
                title = "2G off · SIM 2",
                sub = "Write failed. Old value in place.",
                status = NjRowStatus.Failed,
                actions = listOf(NjRowAction(label = "Restart modem", onClick = {}, icon = "restart_alt")),
            )
            3 -> NjRow(title = "Voice over Wi-Fi", status = NjRowStatus.Paused, showChevron = true, onClick = {})
            else -> NjRow(title = "Carrier lock", sub = "Modem interface not present", status = NjRowStatus.NotOnPhone)
        }
    }
}

@Composable
internal fun GoldenNavRailAndButtons() {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        NjButton(text = "Turn on", onClick = {}, style = NjButtonStyle.Primary)
        NjButtonRow {
            NjButton(text = "Restore", onClick = {}, style = NjButtonStyle.Tonal)
            NjButton(text = "Later", onClick = {}, style = NjButtonStyle.Secondary)
            NjButton(text = "Learn more", onClick = {}, style = NjButtonStyle.Text)
        }
        NjButton(text = "Restart", onClick = {}, style = NjButtonStyle.Tonal, compact = true, icon = "restart_alt")
        NjSegmented(
            segments = listOf(NjSegment("Default"), NjSegment("On"), NjSegment("Off")),
            selectedIndex = 1,
            onSelect = {},
        )
        NjChipRow(
            chips = listOf(NjChipItem("All", selected = true), NjChipItem("SIM 1", selected = false)),
            onChipClick = {},
        )
        Row(Modifier.height(360.dp)) {
            NjNavRail(items = goldenNavItems, selectedIndex = 0, onSelect = {})
        }
    }
}
