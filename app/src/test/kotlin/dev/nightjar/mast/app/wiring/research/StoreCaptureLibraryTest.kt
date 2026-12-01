package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.captures.CaptureKind
import dev.nightjar.mast.research.replay.data.ImportedCapture
import dev.nightjar.mast.research.replay.data.CaptureFormat
import dev.nightjar.mast.research.replay.data.StoredImport
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.RawSliceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StoreCaptureLibraryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val rows = MutableStateFlow<List<RawSliceRow>>(emptyList())
    private val imported = MutableStateFlow<List<ImportedCapture>>(emptyList())
    private val deletedRows = mutableListOf<Long>()
    private val deletedImports = mutableListOf<String>()

    /** The copies in the import folder, as the importer lists them after a restart. */
    private var stored: List<StoredImport> = emptyList()

    private fun slice(id: Long, name: String, toMs: Long, reason: String = "on_demand", state: String = RawSliceState.COMPLETE) =
        RawSliceRow(
            id = id,
            kind = "qmdl",
            fromMs = toMs - 300_000L,
            toMs = toMs,
            fileName = name,
            sizeBytes = 42L,
            sha256 = "ab",
            reason = reason,
            state = state,
            createdMs = toMs,
        )

    private fun library(slicesDir: File, exportDir: File) = StoreCaptureLibrary(
        slices = rows,
        deleteRow = { id -> deletedRows.add(id); rows.value = rows.value.filterNot { it.id == id }; true },
        sliceFile = { name -> File(slicesDir, name) },
        // The test file is plain: the decrypting is the store's job.
        openSlice = { file -> file.inputStream() },
        imported = imported,
        stored = { stored },
        deleteImported = { id -> deletedImports.add(id); stored = stored.filterNot { it.id == id }; true },
        exportDir = { exportDir },
        locationOf = { file -> "content://exports/${file.name}" },
        io = Dispatchers.Unconfined,
    )

    @Test
    fun onlyFinishedLiveLogSlicesAndImportedFilesAreListedNewestFirst() = runBlocking {
        rows.value = listOf(
            slice(1, "a.qmdl", 3_000_000L),
            slice(2, "b.qmdl", 5_000_000L, reason = "incident"),
            slice(3, "c.qmdl", 6_000_000L, state = RawSliceState.WRITING),
        )
        imported.value = listOf(ImportedCapture("0-id", "trace.pcap", CaptureFormat.PCAP, 9L, "cd", 4_000_000L))

        val list = library(folder.newFolder(), folder.newFolder()).captures().first()

        assertThat(list.map { it.name }).containsExactly("trace.pcap", "live-log-19700101-005000.qmdl").inOrder()
        assertThat(list.map { it.kind }).containsExactly(CaptureKind.IMPORTED, CaptureKind.LIVE_LOG).inOrder()
        assertThat(list.last().replay?.id).isEqualTo("slice-a.qmdl")
    }

    @Test
    fun storedImportsListAfterARestartAndThisProcessWins(): Unit = runBlocking {
        val trace = ImportedCapture("1-id", "trace.pcap", CaptureFormat.PCAP, 9L, "cd", 4_000_000L)
        stored = listOf(
            StoredImport("1-id", 9L, 4_000_000L, trace.copy(displayName = "old name.pcap")),
            StoredImport("2-id", 7L, 2_000_000L, ImportedCapture("2-id", "older.qmdl", CaptureFormat.QMDL, 7L, "ef", 2_000_000L)),
            // An older import without its side file: listed, with no Replay source.
            StoredImport("3abcdefgh-id", 5L, 1_000_000L, null),
        )
        imported.value = listOf(trace)

        val list = library(folder.newFolder(), folder.newFolder()).captures().first()

        assertThat(list.map { it.id }).containsExactly("1-id", "2-id", "3abcdefgh-id").inOrder()
        assertThat(list.first().name).isEqualTo("trace.pcap")
        assertThat(list[1].replay?.format).isEqualTo(CaptureFormat.QMDL)
        assertThat(list.last().name).isEqualTo("import-3abcdefg")
        assertThat(list.last().replay).isNull()
        assertThat(list.map { it.kind }.toSet()).containsExactly(CaptureKind.IMPORTED)
    }

    @Test
    fun deletingAStoredImportReadsTheFolderAgain(): Unit = runBlocking {
        stored = listOf(StoredImport("2-id", 7L, 2_000_000L, null))
        val library = library(folder.newFolder(), folder.newFolder())
        assertThat(library.captures().first().map { it.id }).containsExactly("2-id")

        assertThat(library.delete("2-id")).isTrue()

        assertThat(library.captures().first()).isEmpty()
        assertThat(deletedImports).containsExactly("2-id")
    }

    @Test
    fun deletingASliceRemovesTheRowAndTheFile() = runBlocking {
        val dir = folder.newFolder()
        val file = File(dir, "a.qmdl").apply { writeText("x") }
        rows.value = listOf(slice(1, "a.qmdl", 3_000_000L))

        val done = library(dir, folder.newFolder()).delete("slice-a.qmdl")

        assertThat(done).isTrue()
        assertThat(deletedRows).containsExactly(1L)
        assertThat(file.exists()).isFalse()
    }

    @Test
    fun deletingAnImportedFileGoesToTheImporter() = runBlocking {
        val done = library(folder.newFolder(), folder.newFolder()).delete("0-id")

        assertThat(done).isTrue()
        assertThat(deletedImports).containsExactly("0-id")
        assertThat(deletedRows).isEmpty()
    }

    @Test
    fun aSliceThatIsNotListedCannotBeDeleted() = runBlocking {
        assertThat(library(folder.newFolder(), folder.newFolder()).delete("slice-missing.qmdl")).isFalse()
    }

    @Test
    fun sharingCopiesThePlainBytesToTheExportFolder() = runBlocking {
        val dir = folder.newFolder()
        val exports = folder.newFolder()
        File(dir, "a.qmdl").writeText("plain")
        rows.value = listOf(slice(1, "a.qmdl", 3_000_000L))

        val location = library(dir, exports).shareLocation("slice-a.qmdl")

        assertThat(location).isEqualTo("content://exports/live-log-19700101-005000.qmdl")
        assertThat(File(exports, "live-log-19700101-005000.qmdl").readText()).isEqualTo("plain")
    }

    @Test
    fun sharingAnImportedFileOrAMissingFileGivesNull() = runBlocking {
        rows.value = listOf(slice(1, "a.qmdl", 3_000_000L))
        val library = library(folder.newFolder(), folder.newFolder())

        assertThat(library.shareLocation("0-id")).isNull()
        assertThat(library.shareLocation("slice-a.qmdl")).isNull()
    }

    @Test
    fun aSliceIdWithAPathIsNotASliceId() {
        assertThat(StoreCaptureLibrary.fileNameOf("slice-../x")).isNull()
        assertThat(StoreCaptureLibrary.fileNameOf("slice-a.qmdl")).isEqualTo("a.qmdl")
        assertThat(StoreCaptureLibrary.fileNameOf("a.qmdl")).isNull()
    }
}
