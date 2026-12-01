package dev.nightjar.mast.app.wiring.recorder3

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.recorder.slice.SliceKeys
import dev.nightjar.mast.recorder.slice.SliceRow
import dev.nightjar.mast.store.api.EncryptedFiles
import dev.nightjar.mast.store.api.RawDao
import dev.nightjar.mast.store.api.RawFrameRow
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.RawSliceState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.QmdlChunk
import nightjar.contract.v1.QmdlWindowRequest
import nightjar.contract.v1.RawFrameRead
import nightjar.contract.v1.RawFrameReadResult
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class RecorderPortsTest {
    @get:Rule
    val temp = TemporaryFolder()

    /** "Encrypts" by writing the bytes in reverse order, so a test can tell the files apart. */
    private class ReversingFiles : EncryptedFiles {
        override fun sink(file: File): OutputStream = object : OutputStream() {
            private val bytes = java.io.ByteArrayOutputStream()

            override fun write(b: Int) = bytes.write(b)

            override fun close() = file.writeBytes(bytes.toByteArray().reversedArray())
        }

        override fun source(file: File): InputStream = file.readBytes().reversedArray().inputStream()
    }

    /** The raw_slices part of the raw DAO in memory. */
    private class SliceTable : RawDao {
        val rows = MutableStateFlow<List<RawSliceRow>>(emptyList())
        private var nextId = 1L

        override suspend fun insertFrames(rows: List<RawFrameRow>): List<Long> = error("not used")

        override suspend fun framesByRefs(bootId: String, rawRefs: Collection<Long>): List<RawFrameRow> =
            error("not used")

        override suspend fun framesBetween(fromMs: Long, toMs: Long): List<RawFrameRow> = error("not used")

        override suspend fun insertSlice(row: RawSliceRow): Long {
            val id = nextId++
            rows.value = rows.value + row.copy(id = id)
            return id
        }

        override suspend fun updateSlice(row: RawSliceRow): Boolean {
            if (rows.value.none { it.id == row.id }) return false
            rows.value = rows.value.map { if (it.id == row.id) row else it }
            return true
        }

        override suspend fun deleteSlice(id: Long): Boolean {
            if (rows.value.none { it.id == id }) return false
            rows.value = rows.value.filterNot { it.id == id }
            return true
        }

        override suspend fun slice(id: Long): RawSliceRow? = rows.value.firstOrNull { it.id == id }

        override suspend fun slicesBetween(fromMs: Long, toMs: Long): List<RawSliceRow> =
            rows.value.filter { it.toMs >= fromMs && it.fromMs <= toMs }

        override suspend fun slicesForIncident(incidentId: Long): List<RawSliceRow> =
            rows.value.filter { it.incidentId == incidentId }

        override suspend fun unpinnedSliceBytes(): Long =
            rows.value.filter { it.incidentId == null }.sumOf { it.sizeBytes }

        override fun observeSlices(): Flow<List<RawSliceRow>> = rows
    }

    private fun slice(state: String, incidentId: Long? = 3L, size: Long = 10L) = SliceRow(
        fromMs = 1L,
        toMs = 2L,
        fileName = "1_3_1.qmdl",
        sizeBytes = size,
        sha256 = "",
        incidentId = incidentId,
        reason = SliceKeys.REASON_INCIDENT,
        state = state,
        createdMs = 1L,
    )

    @Test
    fun `slice files are encrypted files in the slice folder and are never replaced`() {
        val folder = File(temp.root, EncryptedSliceFiles.FOLDER)
        val files = EncryptedSliceFiles(folder, ReversingFiles())
        files.create("1_3_1.qmdl").use { it.write(byteArrayOf(1, 2, 3)) }
        val file = File(folder, "1_3_1.qmdl")
        // The plaintext never touches the disk: only the store's encoded bytes are there.
        assertThat(file.readBytes()).isEqualTo(byteArrayOf(3, 2, 1))
        assertThat(runCatching { files.create("1_3_1.qmdl") }.exceptionOrNull()).isInstanceOf(IOException::class.java)
        assertThat(file.readBytes()).isEqualTo(byteArrayOf(3, 2, 1))
        assertThat(files.delete("1_3_1.qmdl")).isTrue()
        assertThat(files.delete("1_3_1.qmdl")).isFalse()
    }

    @Test
    fun `a name that is not one plain file name is refused`() {
        val outside = File(temp.root, "keep.txt").apply { writeText("x") }
        val files = EncryptedSliceFiles(File(temp.root, EncryptedSliceFiles.FOLDER), ReversingFiles())
        val tooLong = "x".repeat(EncryptedSliceFiles.MAX_NAME_LENGTH + 1)
        for (name in listOf("", ".", "..", "../keep.txt", "a/b", "a\\b", tooLong)) {
            assertThat(runCatching { files.create(name) }.exceptionOrNull()).isInstanceOf(IOException::class.java)
            assertThat(files.delete(name)).isFalse()
        }
        assertThat(outside.exists()).isTrue()
        assertThat(EncryptedSliceFiles.validName("123_on_demand_4.qmdl")).isTrue()
    }

    @Test
    fun `the slice store maps rows both ways and reports only real states`() = runTest {
        val table = SliceTable()
        val store = StoreSliceStore(table)
        val id = store.insert(slice(SliceKeys.STATE_WRITING).copy(id = 99L))
        assertThat(id).isEqualTo(1L)
        assertThat(store.writing().map { it.id }).containsExactly(1L)
        assertThat(store.hasCompleteSlice(3L)).isFalse()

        val done = store.writing().single().copy(state = SliceKeys.STATE_COMPLETE, sha256 = "ab")
        assertThat(store.update(done)).isTrue()
        assertThat(store.writing()).isEmpty()
        assertThat(store.hasCompleteSlice(3L)).isTrue()
        assertThat(table.rows.value.single().sha256).isEqualTo("ab")

        assertThat(store.update(done.copy(id = 0L))).isFalse()
        assertThat(store.update(done.copy(id = 42L))).isFalse()

        store.insert(slice(SliceKeys.STATE_FAILED, incidentId = null, size = 7L))
        assertThat(store.unpinnedBytes()).isEqualTo(7L)
        assertThat(SliceKeys.STATE_WRITING).isEqualTo(RawSliceState.WRITING)
        assertThat(SliceKeys.STATE_COMPLETE).isEqualTo(RawSliceState.COMPLETE)
        assertThat(SliceKeys.STATE_FAILED).isEqualTo(RawSliceState.FAILED)
    }

    /**
     * A bridge that answers every raw frame read and every modem log window with "not supported",
     * under its own request ID. It sends nothing anywhere.
     */
    private class UnsupportedRequests : BridgeRequests {
        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> = BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendRawFrameRead(
            request: RawFrameRead,
            timeoutMs: Long,
        ): BridgeReply<RawFrameReadResult> = BridgeReply.Answered(
            RawFrameReadResult(
                request_id = BRIDGE_ID,
                version = request.version,
                status = ExtStatus.EXT_STATUS_UNSUPPORTED,
            ),
        )

        override suspend fun sendQmdlWindow(
            request: QmdlWindowRequest,
            timeoutMs: Long,
        ): BridgeReply<List<QmdlChunk>> = BridgeReply.Answered(
            listOf(
                QmdlChunk(
                    request_id = BRIDGE_ID,
                    version = request.version,
                    status = ExtStatus.EXT_STATUS_UNSUPPORTED,
                    index = 0,
                    last = true,
                ),
            ),
        )

        companion object {
            /** The request ID that the bridge client puts on the socket. */
            const val BRIDGE_ID: Long = 900L
        }
    }

    @Test
    fun `the bridge ports pass a not supported answer back under the caller request id`() = runTest {
        val requests = UnsupportedRequests()
        val request = RawFrameRead(request_id = 7, version = 1, boot_id = "b", raw_refs = listOf(1L))
        val read = BridgeRawFrameBridge(requests).read(request)
        assertThat(read.request_id).isEqualTo(7L)
        assertThat(read.status).isEqualTo(ExtStatus.EXT_STATUS_UNSUPPORTED)
        assertThat(read.items).isEmpty()

        val chunks = BridgeQmdlBridge(requests).window(QmdlWindowRequest(request_id = 8, version = 1)).toList()
        assertThat(chunks).hasSize(1)
        assertThat(chunks.single().request_id).isEqualTo(8L)
        assertThat(chunks.single().status).isEqualTo(ExtStatus.EXT_STATUS_UNSUPPORTED)
        assertThat(chunks.single().last).isTrue()
        assertThat(chunks.single().data_.size).isEqualTo(0)
    }
}
