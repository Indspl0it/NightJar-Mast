package dev.nightjar.mast.ui.design.component.sheet

import androidx.compose.runtime.Composable
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.protect.RadioAllowance
import dev.nightjar.mast.ui.design.component.protect.RadioMatrixRow

/*
 * Sample content of the sheets for the TalkBack tests, taken from the design Shield, Lockdown and Export
 * sheets. Labels the components own come from strings_protect_components.xml. The other text is test
 * fixture text with synthetic values only.
 */

internal val sheetKeeps: List<String> = listOf("Calls on 4G, 5G", "Mobile data")

internal val sheetStops: List<String> = listOf("2G and 3G", "Unknown cells", "Unencrypted links")

internal val sheetDurations: List<String> = listOf("1 hour", "Until I leave here", "Until I stop")

@Composable
internal fun SampleLockdownSheet(
    simSlot: Int? = 1,
    selectedDuration: Int = 1,
    keeps: List<String> = sheetKeeps,
    onSelectDuration: (Int) -> Unit = {},
    onLockDown: () -> Unit = {},
    onCancel: () -> Unit = {},
) {
    LockdownSheet(
        simSlot = simSlot,
        keepsWorking = keeps,
        stops = sheetStops,
        durations = sheetDurations,
        selectedDuration = selectedDuration,
        onSelectDuration = onSelectDuration,
        onLockDown = onLockDown,
        onCancel = onCancel,
        onDismiss = {},
        placeNote = "Ends on exit from the saved place.",
        preview = sheetLockdownPreview,
        effect = "Strictest settings. Ends 15:16. Prevent settings return after that.",
        changeLabel = "Changes from Prevent",
        voiceNote = "VoLTE on: calls stay on 4G and 5G.",
    )
}

internal val sheetLockdownPreview: List<RadioMatrixRow> = listOf(1, 2).map { slot ->
    RadioMatrixRow(
        label = "SIM $slot",
        allowance = mapOf(
            ChartNetworkType.FiveG to RadioAllowance.Allowed,
            ChartNetworkType.FourG to RadioAllowance.Allowed,
            ChartNetworkType.ThreeG to RadioAllowance.Blocked,
            ChartNetworkType.TwoG to RadioAllowance.Blocked,
        ),
        locked = true,
        encryptionText = "Required",
        wifiCalling = false,
        changedTypes = setOf(ChartNetworkType.ThreeG),
        wifiCallingChanged = true,
    )
}

@Composable
internal fun SampleExportSheet(
    format: ExportFormat? = ExportFormat.Summary,
    maskIdentifiers: Boolean = true,
    sizeLine: String? = "Summary · 14:01–14:05 · About 180 KB",
    onFormatChange: (ExportFormat) -> Unit = {},
    onShare: () -> Unit = {},
) {
    ExportSheet(
        subtitle = "The file stays on this phone until you share it.",
        ranges = listOf("This incident", "Day", "7 days"),
        selectedRange = 0,
        format = format,
        onFormatChange = onFormatChange,
        maskIdentifiers = maskIdentifiers,
        onMaskIdentifiersChange = {},
        includeLocation = false,
        onIncludeLocationChange = {},
        sizeLine = sizeLine,
        onShare = onShare,
        onDismiss = {},
    )
}
