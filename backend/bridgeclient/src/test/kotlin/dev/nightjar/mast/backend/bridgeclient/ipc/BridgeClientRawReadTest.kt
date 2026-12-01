package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.async
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.Frame
import nightjar.contract.v1.QmdlChunk
import nightjar.contract.v1.QmdlWindowRequest
import nightjar.contract.v1.RawFrameRead
import nightjar.contract.v1.RawFrameReadResult
import nightjar.contract.v1.RawSource
import okio.ByteString.Companion.toByteString
import org.junit.Test

class BridgeClientRawReadTest {

    @Test
    fun rawFrameReadGetsTheAnswerWithItsId() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = async {
                client.sendRawFrameRead(RawFrameRead(version = 1, boot_id = "b", raw_refs = listOf(5L)), 2_000L)
            }
            eventually { bridge.received.any { it.raw_frame_read != null } }
            val sent = bridge.receivedOf { it.raw_frame_read }.single()
            assertThat(sent.request_id).isNotEqualTo(0L)
            assertThat(sent.raw_refs).containsExactly(5L)
            val item = RawFrameReadResult.Item(
                raw_ref = 5L,
                status = ExtStatus.EXT_STATUS_OK,
                source = RawSource.RAW_SOURCE_META,
                data_ = byteArrayOf(0x9E.toByte(), 1).toByteString(),
            )
            bridge.send(
                Frame(
                    raw_frame_read_result = RawFrameReadResult(
                        request_id = sent.request_id,
                        status = ExtStatus.EXT_STATUS_OK,
                        items = listOf(item),
                    ),
                ),
            )
            val answer = reply.await()
            assertThat(answer).isInstanceOf(BridgeReply.Answered::class.java)
            val result = (answer as BridgeReply.Answered<RawFrameReadResult>).value
            assertThat(result.items.single().source).isEqualTo(RawSource.RAW_SOURCE_META)
        } finally {
            client.stop()
        }
    }

    @Test
    fun qmdlWindowCollectsEveryChunkUpToTheLast() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = async {
                client.sendQmdlWindow(QmdlWindowRequest(version = 1, from_elapsed_ns = 1L, to_elapsed_ns = 2L), 2_000L)
            }
            eventually { bridge.received.any { it.qmdl_window_request != null } }
            val id = bridge.receivedOf { it.qmdl_window_request }.single().request_id
            assertThat(id).isNotEqualTo(0L)
            bridge.send(Frame(qmdl_chunk = chunk(id, index = 0, last = false, total = 0L)))
            bridge.send(Frame(qmdl_chunk = chunk(id, index = 1, last = true, total = 4L)))
            val answer = reply.await()
            assertThat(answer).isInstanceOf(BridgeReply.Answered::class.java)
            val chunks = (answer as BridgeReply.Answered<List<QmdlChunk>>).value
            assertThat(chunks.map { it.index }).containsExactly(0, 1).inOrder()
            assertThat(chunks.last().last).isTrue()
        } finally {
            client.stop()
        }
    }

    @Test
    fun aQmdlChunkThatNoOneWaitsForIsCountedLate() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val before = client.stats.value.lateReplies
            bridge.send(Frame(qmdl_chunk = chunk(99L, index = 0, last = true, total = 2L)))
            eventually { client.stats.value.lateReplies > before }
            assertThat(client.health.value.state).isEqualTo(BridgeState.UP)
        } finally {
            client.stop()
        }
    }

    private fun chunk(id: Long, index: Int, last: Boolean, total: Long) = QmdlChunk(
        request_id = id,
        version = 1,
        status = ExtStatus.EXT_STATUS_OK,
        index = index,
        data_ = byteArrayOf(1, 2).toByteString(),
        last = last,
        total_bytes = total,
    )
}
