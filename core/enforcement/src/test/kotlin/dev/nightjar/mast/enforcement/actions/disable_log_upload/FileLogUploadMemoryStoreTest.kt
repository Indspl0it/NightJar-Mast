package dev.nightjar.mast.enforcement.actions.disable_log_upload

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileLogUploadMemoryStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun store(file: File) = FileLogUploadMemoryStore(file, Dispatchers.Unconfined)

    @Test
    fun `a missing file reads as an empty memory and a saved memory reads back`() = runTest {
        val file = File(folder.root, "actions/memory.json")
        val store = store(file)
        assertThat(store.load()).isEqualTo(LogUploadMemoryState())

        val state = LogUploadMemoryState().with(
            LogUploadSnapshot(
                txn = "7",
                items = mapOf("pkg:com.example.a" to "enabled", "set:global/bug_report" to null),
                held = emptyMap(),
            ),
            held = mapOf("pkg:com.example.a" to "enabled"),
        )
        assertThat(store.save(state)).isTrue()
        assertThat(store(file).load()).isEqualTo(state)
    }

    @Test
    fun `a damaged or oversized file cannot be read`() = runTest {
        val file = folder.newFile("memory.json")
        file.writeText("{not json")
        assertThat(store(file).load()).isNull()

        file.writeText("x".repeat((FileLogUploadMemoryStore.MAX_FILE_BYTES + 1).toInt()))
        assertThat(store(file).load()).isNull()
    }

    @Test
    fun `only the newest snapshots are kept`() {
        var state = LogUploadMemoryState()
        repeat(LogUploadMemoryState.MAX_SNAPSHOTS + 5) { index ->
            state = state.with(LogUploadSnapshot(index.toString(), emptyMap(), emptyMap()), emptyMap())
        }
        assertThat(state.snapshots).hasSize(LogUploadMemoryState.MAX_SNAPSHOTS)
        assertThat(state.snapshot("0")).isNull()
        assertThat(state.snapshot((LogUploadMemoryState.MAX_SNAPSHOTS + 4).toString())).isNotNull()
    }
}
