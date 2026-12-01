package dev.nightjar.mast.downloader.report

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.time.Duration.Companion.days

class DownloadLogRetentionTest {

    @Test
    fun rowsOlderThan90DaysAreRemovedByRequestTime() {
        val rule = DownloadLogRetention.rule

        assertThat(rule.table).isEqualTo("downloads")
        assertThat(rule.timeColumn).isEqualTo("ts_ms")
        assertThat(rule.window).isEqualTo(90.days)
        assertThat(rule.capBytes).isNull()
        assertThat(rule.cutoffMs(NOW_MS)).isEqualTo(NOW_MS - 90 * DAY_MS)
    }

    @Test
    fun noPinKeepsADownloadRow() {
        assertThat(DownloadLogRetention.rule.pinAware).isFalse()
    }
}
