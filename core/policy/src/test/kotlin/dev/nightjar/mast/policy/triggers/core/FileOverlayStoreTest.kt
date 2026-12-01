package dev.nightjar.mast.policy.triggers.core

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.trigger.TriggerKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileOverlayStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val record = StoredOverlay(
        triggerId = "night",
        kind = TriggerKind.SCHEDULE,
        reasonKey = "reason_night",
        startMs = 100,
        untilMs = 200,
        values = mapOf("block_2g" to "on", "unknown_towers" to "interval_hours:6"),
    )

    @Test
    fun `stored overlays read back and a missing file reads as empty`() = runTest {
        val file = File(folder.root, "policy/overlays.json")
        val store = FileOverlayStore(file, Dispatchers.Unconfined)
        assertThat(store.load()).isEmpty()
        store.save(listOf(record))
        assertThat(FileOverlayStore(file, Dispatchers.Unconfined).load()).containsExactly(record)
        store.save(emptyList())
        assertThat(store.load()).isEmpty()
    }

    @Test
    fun `a damaged, unknown or too large file reads as empty`() = runTest {
        val file = folder.newFile("overlays.json")
        val store = FileOverlayStore(file, Dispatchers.Unconfined)
        file.writeText("[{\"trigger_id\": 3")
        assertThat(store.load()).isEmpty()
        file.writeText("[{\"trigger_id\":\"a\",\"kind\":\"TELEPATHY\",\"reason_key\":\"r\",\"start_ms\":1}]")
        assertThat(store.load()).isEmpty()
        file.writeText("[" + "x".repeat(70_000) + "]")
        assertThat(store.load()).isEmpty()
    }

    @Test
    fun `a record restores only while its end time is ahead and its values are valid`() {
        assertThat(record.restore(nowMs = 150)?.values?.keys).containsExactly("block_2g", "unknown_towers")
        assertThat(record.restore(nowMs = 200)).isNull()
        assertThat(record.copy(untilMs = null).restore(nowMs = 150)).isNull()
        assertThat(record.copy(startMs = 300, untilMs = 250).restore(nowMs = 150)).isNull()
        assertThat(record.copy(values = mapOf("block_2g" to "sometimes")).restore(nowMs = 150)).isNull()
        assertThat(record.copy(values = mapOf("Bad Key" to "on")).restore(nowMs = 150)).isNull()
        assertThat(record.copy(triggerId = "").restore(nowMs = 150)).isNull()
    }
}
