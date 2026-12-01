package dev.nightjar.mast.store.export.pcap

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File

/** Each reason names a string that the export sheet has in English. */
class PcapReasonStringsTest {

    private fun names(locale: String): Set<String> {
        // Unit tests run in the module folder: core/store.
        val file = File("../../ui/feature-incident/src/main/res/$locale/strings_export.xml")
        assertThat(file.isFile).isTrue()
        return Regex("<string name=\"([a-z0-9_]+)\"").findAll(file.readText()).map { it.groupValues[1] }.toSet()
    }

    @Test
    fun everyReasonHasItsSheetString() {
        val english = names("values")
        for (reason in PcapUnavailableReason.entries) {
            assertThat(english).contains(reason.stringName)
        }
    }

    @Test
    fun theEncryptedLogsReasonShowsTheAgreedText() {
        val text = File("../../ui/feature-incident/src/main/res/values/strings_export.xml").readText()
        assertThat(text).contains(
            "<string name=\"${PcapUnavailableReason.ENCRYPTED_LOGS.stringName}\">Messages are encrypted in this phone\\'s logs</string>",
        )
    }

    @Test
    fun theTierMapsToTheReasons() {
        assertThat(PcapAvailability.forTier("T1")).isEqualTo(PcapAvailability.Unavailable(PcapUnavailableReason.ENCRYPTED_LOGS))
        assertThat(PcapAvailability.forTier("t3")).isEqualTo(PcapAvailability.Unavailable(PcapUnavailableReason.ENCRYPTED_LOGS))
        assertThat(PcapAvailability.forTier("T4")).isEqualTo(PcapAvailability.Unavailable(PcapUnavailableReason.NO_MODEM_LOG))
        assertThat(PcapAvailability.forTier(null)).isEqualTo(PcapAvailability.Unavailable(PcapUnavailableReason.TIER_UNKNOWN))
        assertThat(PcapAvailability.forTier("T2")).isEqualTo(PcapAvailability.Available)
    }
}
