package dev.nightjar.mast.ui.design.component.evidence

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.time.ZoneOffset
import java.util.Locale

/*
 * Previews of the evidence rows as in the design Evidence raw log, dark and light, at the 390 dp design
 * width. Times are synthetic and in UTC. The unknown type shows the key and value fallback.
 */

private const val PREVIEW_WIDTH = 390

/* 2026-11-22 14:01:12.408 UTC, a synthetic time. */
private const val START = 1_795_356_072_408L

private val sampleEvents = listOf(
    EvidenceEvent(EvidenceEventTypes.RRC_RELEASE, START, layer = "LTE RRC", sizeBytes = 18),
    EvidenceEvent(EvidenceEventTypes.LOCATION_UPDATE, START + 1_702, layer = "GSM MM", sizeBytes = 21),
    EvidenceEvent(
        EvidenceEventTypes.IDENTITY_REQUEST,
        START + 51_109,
        layer = "GSM MM",
        sizeBytes = 3,
        fields = listOf(EvidenceField(EvidenceFieldKeys.IDENTITY_TYPE, "IMSI")),
    ),
    EvidenceEvent(EvidenceEventTypes.IDENTITY_RESPONSE, START + 51_594, layer = "GSM MM", sizeBytes = 11),
    EvidenceEvent(
        EvidenceEventTypes.CIPHER_MODE_COMMAND,
        START + 53_232,
        layer = "GSM RR",
        fields = listOf(EvidenceField(EvidenceFieldKeys.ALGORITHM, "SC=0")),
        highlighted = true,
    ),
    EvidenceEvent(EvidenceEventTypes.POLICY_ACTION, START + 258_797, label = "2G disabled by NightJar"),
    EvidenceEvent(
        type = "paging_burst",
        atMillis = null,
        layer = "LTE RRC",
        fields = listOf(
            EvidenceField("pages", "14"),
            EvidenceField("imsi", "001010000000001"),
            EvidenceField("cause", null),
        ),
    ),
)

@Composable
private fun EvidencePreviewHost(dark: Boolean) {
    NjMastTheme(dark = dark) {
        val format = EvidenceFormat(Locale.US, ZoneOffset.UTC, is24Hour = true)
        Column(modifier = Modifier.background(NjMastTheme.colors.surface1)) {
            sampleEvents.forEach { EvidenceRow(it, format = format) }
        }
    }
}

@Preview(name = "Evidence rows, dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun EvidenceRowsDarkPreview() = EvidencePreviewHost(dark = true)

@Preview(name = "Evidence rows, light", widthDp = PREVIEW_WIDTH)
@Composable
private fun EvidenceRowsLightPreview() = EvidencePreviewHost(dark = false)

@Preview(name = "Evidence rows, 200 % font", widthDp = PREVIEW_WIDTH, fontScale = 2f)
@Composable
private fun EvidenceRowsLargeFontPreview() = EvidencePreviewHost(dark = true)

@Preview(name = "Evidence rows, right to left", widthDp = PREVIEW_WIDTH, locale = "ar")
@Composable
private fun EvidenceRowsRtlPreview() = EvidencePreviewHost(dark = true)
