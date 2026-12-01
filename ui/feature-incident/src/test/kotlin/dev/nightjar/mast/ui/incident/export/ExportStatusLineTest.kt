package dev.nightjar.mast.ui.incident.export

import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.ui.design.component.sheet.ExportFormat
import dev.nightjar.mast.ui.incident.detail.IncidentFixtures
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The status line rules of the export sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rGB")
class ExportStatusLineTest {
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
}
