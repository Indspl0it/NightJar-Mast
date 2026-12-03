package dev.nightjar.mast.ui.incident.export

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.ui.design.component.sheet.ExportFormat
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.incident.detail.IncidentFixtures
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the export sheet in the shared matrix (dark and light): every range, the evidence pack
 * off, building, failed, empty, no exporter and recent exports. The status line rules sit here too.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class ExportScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private val day = 86_400_000L

    private val incident = ExportUiState(
        scope = ExportScope.OneIncident(1, IncidentType.ENCRYPTION_OFF, IncidentFixtures.START_MS, 0, Verdict.LIKELY_ATTACK),
        format = ExportFormat.Summary,
        maskIdentifiers = true,
        includeLocation = false,
        share = ShareState.Idle,
        estimate = ExportSizeEstimate(bytes = 180_000L, upperBound = false),
        ranges = ExportRange.entries.toList(),
        range = ExportRange.INCIDENT,
    )

    private fun golden(name: String, state: ExportUiState) =
        screenshots.njScreenshot(name, height = 1400.dp) { Sheet(state) }

    @Composable
    private fun Sheet(state: ExportUiState) {
        ExportSheetContent(
            state = state,
            onRange = {},
            onFormat = {},
            onMask = {},
            onLocation = {},
            onShare = {},
            onDismiss = {},
        )
    }

    @Test
    fun incidentRange() = golden("export_incident", incident)

    @Test
    fun dayRange() = golden(
        "export_day",
        incident.copy(
            scope = ExportScope.OneDay(IncidentFixtures.START_MS - 14 * 3_600_000L, IncidentFixtures.START_MS),
            range = ExportRange.DAY,
        ),
    )

    @Test
    fun weekWithoutIncident() = golden(
        "export_week_no_incident",
        incident.copy(
            scope = ExportScope.LastWeek(IncidentFixtures.START_MS - 7 * day, IncidentFixtures.START_MS),
            ranges = listOf(ExportRange.DAY, ExportRange.WEEK),
            range = ExportRange.WEEK,
        ),
    )

    /** Opened from the Timeline: the shown window is offered first and selected. */
    @Test
    fun shownRangeFromTimeline() = golden(
        "export_shown_range",
        incident.copy(
            scope = ExportScope.Shown(IncidentFixtures.START_MS - 30 * day, IncidentFixtures.START_MS),
            ranges = listOf(ExportRange.SHOWN, ExportRange.DAY, ExportRange.WEEK),
            range = ExportRange.SHOWN,
        ),
    )

    @Test
    fun unmaskedFullLogReady() = golden(
        "export_unmasked_ready",
        incident.copy(
            format = ExportFormat.FullLog,
            maskIdentifiers = false,
            includeLocation = true,
            share = ShareState.Ready("content://x/report", 48_000),
        ),
    )

    @Test
    fun evidencePackOffWithEncryptedLogs() = golden(
        "export_pcap_encrypted_logs",
        incident.copy(pcapBlock = PcapBlock.ENCRYPTED_LOGS),
    )

    @Test
    fun evidencePackOffWithoutModemLog() = golden(
        "export_pcap_no_modem_log",
        incident.copy(pcapBlock = PcapBlock.NO_MODEM_LOG),
    )

    @Test
    fun building() = golden("export_building", incident.copy(share = ShareState.Building))

    @Test
    fun failed() = golden("export_failed", incident.copy(share = ShareState.Failed("disk full")))

    @Test
    fun empty() = golden("export_empty", incident.copy(share = ShareState.Empty, estimate = null))

    @Test
    fun noExporter() = golden("export_unavailable", incident.copy(share = ShareState.Unavailable, estimate = null))

    @Test
    fun recentExports() = golden(
        "export_recent",
        incident.copy(
            recent = listOf(
                RecentExport(2, IncidentFixtures.START_MS - 3_600_000L, 180_000L, "pdf", "content://x/a.pdf"),
                RecentExport(1, IncidentFixtures.START_MS - 30 * 3_600_000L, 4_096L, null, null),
            ),
        ),
    )

    @Test
    fun `status line warns when identifiers are not masked`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertThat(statusLine(context, incident.copy(estimate = null))).isEmpty()
        val line = statusLine(context, incident.copy(estimate = null, maskIdentifiers = false))
        assertThat(line).contains("full SIM ID")
        assertThat(statusLine(context, incident.copy(share = ShareState.Unavailable))).contains("not available")
    }

    @Test
    fun `status line shows the estimate before the file is made`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertThat(statusLine(context, incident)).startsWith("About")
        assertThat(statusLine(context, incident.copy(estimate = ExportSizeEstimate(5_000_000L, upperBound = true))))
            .startsWith("Up to")
    }

    @Test
    fun `status line shows the records read while the file is made`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val building = incident.copy(share = ShareState.Building, estimate = null)
        assertThat(statusLine(context, building)).isEqualTo("Making the file…")
        assertThat(statusLine(context, building.copy(progress = ExportProgress.Reading(12_345L))))
            .isEqualTo("Reading records · 12,345")
        assertThat(statusLine(context, building.copy(progress = ExportProgress.Saving)))
            .isEqualTo("Saving to Documents/NightJar/Mast…")
    }

    @Test
    fun `status line says where the built file was saved`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val ready = incident.copy(share = ShareState.Ready("content://x/a.txt", 2_000_000L), estimate = null)
        assertThat(statusLine(context, ready.copy(progress = ExportProgress.Saved)))
            .startsWith("Saved in Documents/NightJar/Mast")
        val failed = statusLine(context, ready.copy(progress = ExportProgress.SaveFailed))
        assertThat(failed).startsWith("File ready")
        assertThat(failed).contains("Save to Documents failed")
    }
}
