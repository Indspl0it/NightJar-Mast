package dev.nightjar.mast.ui.health.detail

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.health.vm.RestartUi
import org.junit.Test

class CrashListContentTest {
    @Test
    fun `unknown restarts say not known`() {
        assertThat(crashListContent(null)).isEqualTo(CrashListContent.NotKnown)
    }

    @Test
    fun `empty list says no restart`() {
        assertThat(crashListContent(emptyList())).isEqualTo(CrashListContent.Empty)
    }

    @Test
    fun `populated list is newest first`() {
        val old = RestartUi(atMs = 1_000, durationMs = 60_000, placeName = null)
        val new = RestartUi(atMs = 9_000, durationMs = 5_000, placeName = "Office")
        assertThat(crashListContent(listOf(old, new))).isEqualTo(CrashListContent.Items(listOf(new, old), hidden = 0))
    }

    @Test
    fun `long list is capped and counts the hidden rows`() {
        val many = (1..MAX_CRASH_ROWS + 3).map { RestartUi(atMs = it.toLong(), durationMs = 1, placeName = null) }
        val content = crashListContent(many) as CrashListContent.Items
        assertThat(content.restarts).hasSize(MAX_CRASH_ROWS)
        assertThat(content.restarts.first().atMs).isEqualTo((MAX_CRASH_ROWS + 3).toLong())
        assertThat(content.hidden).isEqualTo(3)
    }
}
