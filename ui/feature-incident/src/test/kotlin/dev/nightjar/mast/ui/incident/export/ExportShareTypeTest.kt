package dev.nightjar.mast.ui.incident.export

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.component.sheet.ExportFormat
import org.junit.Test

class ExportShareTypeTest {

    @Test
    fun `the share type comes from the file name, without the content provider`() {
        assertThat(mimeTypeOf("nightjar-evidence-20261124-1000.pdf")).isEqualTo("application/pdf")
        assertThat(mimeTypeOf("nightjar-evidence-20261124-1000.TXT")).isEqualTo("text/plain")
        assertThat(mimeTypeOf("nightjar-evidence-20261124-1000.pcap")).isEqualTo("application/vnd.tcpdump.pcap")
        assertThat(mimeTypeOf("nightjar-evidence-20261124-1000.zip")).isEqualTo("application/zip")
        assertThat(mimeTypeOf("report")).isEqualTo("application/octet-stream")
        assertThat(mimeTypeOf(null)).isEqualTo("application/octet-stream")
    }

    @Test
    fun `every sheet choice has its own format ID`() {
        val ids = ExportFormat.entries.map(ExportFormatIds::of)

        assertThat(ids).containsNoDuplicates()
        assertThat(ids).containsExactly(
            ExportFormatIds.SUMMARY_PDF,
            ExportFormatIds.EVIDENCE_PCAP,
            ExportFormatIds.FULL_LOG_TEXT,
        )
    }
}
