package dev.nightjar.mast.app.wiring.recorder3

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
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
import org.junit.Test
import java.io.IOException

class BridgeRecorderBridgesTest {

    /** Answers raw reads and windows with fixed replies. The client gives its own request ID. */
    private class FakeRequests(
        private val read: BridgeReply<RawFrameReadResult>,
        private val window: BridgeReply<List<QmdlChunk>>,
    ) : BridgeRequests {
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
        ): BridgeReply<RawFrameReadResult> = read

        override suspend fun sendQmdlWindow(
            request: QmdlWindowRequest,
            timeoutMs: Long,
        ): BridgeReply<List<QmdlChunk>> = window
    }

    private val notSent = BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

    @Test
    fun aRawReadAnswerGetsTheCopierRequestId() = runTest {
        val answer = RawFrameReadResult(request_id = 900L, status = ExtStatus.EXT_STATUS_OK)
        val bridge = BridgeRawFrameBridge(FakeRequests(BridgeReply.Answered(answer), notSent))
        val result = bridge.read(RawFrameRead(request_id = 7L, version = 1, boot_id = "b", raw_refs = listOf(1L)))
        assertThat(result.request_id).isEqualTo(7L)
        assertThat(result.status).isEqualTo(ExtStatus.EXT_STATUS_OK)
    }

    @Test(expected = IOException::class)
    fun aRawReadThatWasNotSentThrows() = runTest {
        BridgeRawFrameBridge(FakeRequests(notSent, notSent)).read(RawFrameRead(request_id = 1L))
    }

    @Test(expected = IOException::class)
    fun aRawReadWithoutAnswerThrows() = runTest {
        val unknown = BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)
        BridgeRawFrameBridge(FakeRequests(unknown, notSent)).read(RawFrameRead(request_id = 1L))
    }

    @Test
    fun aWindowEmitsEveryChunkWithTheWriterRequestId() = runTest {
        val chunks = listOf(
            QmdlChunk(request_id = 900L, status = ExtStatus.EXT_STATUS_OK, index = 0),
            QmdlChunk(request_id = 900L, status = ExtStatus.EXT_STATUS_OK, index = 1, last = true),
        )
        val bridge = BridgeQmdlBridge(FakeRequests(notSent, BridgeReply.Answered(chunks)))
        val got = bridge.window(QmdlWindowRequest(request_id = 8L, version = 1)).toList()
        assertThat(got.map { it.request_id }).containsExactly(8L, 8L)
        assertThat(got.map { it.index }).containsExactly(0, 1).inOrder()
        assertThat(got.last().last).isTrue()
    }

    @Test(expected = IOException::class)
    fun aWindowThatWasNotSentThrows() = runTest {
        BridgeQmdlBridge(FakeRequests(notSent, notSent)).window(QmdlWindowRequest(request_id = 8L)).toList()
    }
}
