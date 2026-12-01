package dev.nightjar.mast.ui.design.component.protect

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.sheet.ExportFormat
import dev.nightjar.mast.ui.design.component.sheet.ExportSheet
import dev.nightjar.mast.ui.design.component.sheet.LockdownSheet
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/*
 * Previews of every protect and sheet component, dark and light, at the 390 dp design width. Labels the
 * components own come from strings_protect_components.xml. Sheet lines and list items belong to the
 * feature modules, so the previews use synthetic sample text for them.
 */

private const val PREVIEW_WIDTH = 390
private const val PREVIEW_HEIGHT = 844

@Composable
private fun PreviewHost(dark: Boolean, padded: Boolean = true, content: @Composable () -> Unit) {
    NjMastTheme(dark = dark) {
        Box(
            modifier = Modifier
                .background(NjMastTheme.colors.bg)
                .padding(if (padded) NjMastTheme.spacing.screenSide else 0.dp),
        ) { content() }
    }
}

@Composable
private fun ComponentsSample() {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        LevelSegment(level = ProtectLevel.Guard, onSelect = {})
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            TowerPin(kind = TowerPinKind.Known)
            TowerPin(kind = TowerPinKind.New)
            TowerPin(kind = TowerPinKind.Alert)
        }
    }
}

@Preview(name = "Protect components, dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun ComponentsDarkPreview() = PreviewHost(dark = true) { ComponentsSample() }

@Preview(name = "Protect components, light", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Composable
private fun ComponentsLightPreview() = PreviewHost(dark = false) { ComponentsSample() }

@Composable
private fun LockdownSheetSample() {
    LockdownSheet(
        simSlot = 1,
        keepsWorking = listOf("Calls on 4G, 5G", "Mobile data"),
        stops = listOf("2G and 3G", "Unknown cells", "Unencrypted links"),
        durations = listOf("1 hour", "Until I leave here", "Until I stop"),
        selectedDuration = 1,
        onSelectDuration = {},
        onLockDown = {},
        onCancel = {},
        onDismiss = {},
        placeNote = "Ends on exit from the saved place.",
    )
}

@Composable
private fun ExportSheetSample() {
    ExportSheet(
        subtitle = "Forced onto 2G · Today 14:02 · SIM 1",
        format = ExportFormat.Summary,
        onFormatChange = {},
        maskIdentifiers = true,
        onMaskIdentifiersChange = {},
        includeLocation = false,
        onIncludeLocationChange = {},
        sizeLine = "About 240 KB · 2 pages",
        onShare = {},
        onDismiss = {},
    )
}

@Composable
private fun SheetHost(dark: Boolean, content: @Composable () -> Unit) {
    NjMastTheme(dark = dark) {
        Box(
            modifier = Modifier
                .size(width = PREVIEW_WIDTH.dp, height = PREVIEW_HEIGHT.dp)
                .background(NjMastTheme.colors.bg),
        ) { content() }
    }
}

@Preview(name = "Lockdown sheet, dark", widthDp = PREVIEW_WIDTH, heightDp = PREVIEW_HEIGHT, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun LockdownSheetDarkPreview() = SheetHost(dark = true) { LockdownSheetSample() }

@Preview(name = "Lockdown sheet, light", widthDp = PREVIEW_WIDTH, heightDp = PREVIEW_HEIGHT, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Composable
private fun LockdownSheetLightPreview() = SheetHost(dark = false) { LockdownSheetSample() }

@Preview(name = "Export sheet, dark", widthDp = PREVIEW_WIDTH, heightDp = PREVIEW_HEIGHT, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun ExportSheetDarkPreview() = SheetHost(dark = true) { ExportSheetSample() }

@Preview(name = "Export sheet, light", widthDp = PREVIEW_WIDTH, heightDp = PREVIEW_HEIGHT, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Composable
private fun ExportSheetLightPreview() = SheetHost(dark = false) { ExportSheetSample() }
