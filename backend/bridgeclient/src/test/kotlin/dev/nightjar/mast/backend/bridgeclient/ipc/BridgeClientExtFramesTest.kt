package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.flowOf
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.FileRead
import nightjar.contract.v1.FileReadResult
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.OfflineDecodeRequest
import nightjar.contract.v1.OfflineDecodeResult
import nightjar.contract.v1.RingDrain
import nightjar.contract.v1.RingEvents
import okio.Buffer
import okio.ByteString.Companion.toByteString
import org.junit.Test

/** The ring drain, file read and offline decode frames. */
class BridgeClientExtFramesTest {

    @Test
    fun ringDrainDeliversEachPartInOrderAndEndsOnTheLastPart() = runBridgeTest {
        val bridge = FakeBridge().apply {
            ringDrainAnswer = {
                listOf(
                    RingEvents(request_id = it.request_id, version = 1, status = ExtStatus.EXT_STATUS_OK, events = listOf(NormalizedEvent(seq = 1L))),
                    RingEvents(request_id = it.request_id, version = 1, status = ExtStatus.EXT_STATUS_OK, events = listOf(NormalizedEvent(seq = 2L))),
                    RingEvents(request_id = it.request_id, version = 1, status = ExtStatus.EXT_STATUS_OK, last = true, missing = 3L),
                )
            }
        }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val seen = mutableListOf<Long>()
            val reply = client.sendRingDrain(RingDrain(from_seq = 1L), 2_000L) { events -> seen += events.map { it.seq } }
            assertThat(seen).containsExactly(1L, 2L).inOrder()
            val last = (reply as BridgeReply.Answered).value
            assertThat(last.last).isTrue()
            assertThat(last.missing).isEqualTo(3L)
            assertThat(bridge.receivedOf { it.ring_drain }.single().request_id).isNotEqualTo(0L)
        } finally {
            client.stop()
        }
    }

    @Test
    fun ringDrainErrorPartEndsTheDrain() = runBridgeTest {
        val bridge = FakeBridge().apply {
            ringDrainAnswer = {
                listOf(RingEvents(request_id = it.request_id, version = 1, status = ExtStatus.EXT_STATUS_REFUSED))
            }
        }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = client.sendRingDrain(RingDrain(), 2_000L) { }
            assertThat((reply as BridgeReply.Answered).value.status).isEqualTo(ExtStatus.EXT_STATUS_REFUSED)
        } finally {
            client.stop()
        }
    }

    @Test
    fun fileReadGetsTheAnswerWithItsId() = runBridgeTest {
        val bridge = FakeBridge().apply {
            fileReadAnswer = {
                FileReadResult(
                    request_id = it.request_id,
                    version = 1,
                    status = ExtStatus.EXT_STATUS_OK,
                    data_ = byteArrayOf(7, 8).toByteString(),
                    file_size = 2L,
                    eof = true,
                )
            }
        }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = client.sendFileRead(FileRead(path = "/data/vendor/gnss/gps.conf", max_bytes = 100), 2_000L)
            val result = (reply as BridgeReply.Answered).value
            assertThat(result.data_).isEqualTo(byteArrayOf(7, 8).toByteString())
            assertThat(result.eof).isTrue()
            val sent = bridge.receivedOf { it.file_read }.single()
            assertThat(sent.path).isEqualTo("/data/vendor/gnss/gps.conf")
            assertThat(sent.request_id).isNotEqualTo(0L)
        } finally {
            client.stop()
        }
    }

    @Test
    fun fileReadWithoutAnswerTimesOut() = runBridgeTest {
        val bridge = FakeBridge().apply { fileReadAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = client.sendFileRead(FileRead(path = "/x"), 100L)
            assertThat(reply).isEqualTo(BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT))
        } finally {
            client.stop()
        }
    }

    @Test
    fun offlineDecodeSendsOrderedChunksWithTheLastFlagAndCollectsTheParts() = runBridgeTest {
        val bridge = FakeBridge().apply {
            offlineDecodeAnswer = {
                listOf(
                    OfflineDecodeResult(
                        request_id = it.first().request_id,
                        version = 1,
                        status = ExtStatus.EXT_STATUS_OK,
                        events = listOf(NormalizedEvent(seq = 5L)),
                    ),
                    OfflineDecodeResult(request_id = it.first().request_id, version = 1, status = ExtStatus.EXT_STATUS_OK, last = true),
                )
            }
        }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val big = ByteArray(BridgeClient.OFFLINE_DECODE_CHUNK_BYTES + 10) { (it % 100).toByte() }.toByteString()
            val parts = mutableListOf<OfflineDecodeResult>()
            val reply = client.sendOfflineDecode(
                OfflineDecodeRequest.Format.FORMAT_QMDL,
                flowOf(big, ByteArray(3) { 1 }.toByteString()),
                2_000L,
            ) { parts += it }
            assertThat((reply as BridgeReply.Answered).value.last).isTrue()
            assertThat(parts).hasSize(2)

            val sent = bridge.receivedOf { it.offline_decode_request }
            assertThat(sent.map { it.index }).containsExactly(0, 1, 2).inOrder()
            assertThat(sent.map { it.last }).containsExactly(false, false, true).inOrder()
            assertThat(sent.map { it.request_id }.distinct()).hasSize(1)
            assertThat(sent.all { it.format == OfflineDecodeRequest.Format.FORMAT_QMDL }).isTrue()
            val joined = Buffer().apply { sent.forEach { write(it.data_) } }.readByteString()
            assertThat(joined.size).isEqualTo(BridgeClient.OFFLINE_DECODE_CHUNK_BYTES + 13)
        } finally {
            client.stop()
        }
    }

    @Test
    fun anEmptyImportedFileSendsOneEmptyLastChunk() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            client.sendOfflineDecode(OfflineDecodeRequest.Format.FORMAT_HDLC, flowOf(), 2_000L) { }
            val sent = bridge.receivedOf { it.offline_decode_request }.single()
            assertThat(sent.last).isTrue()
            assertThat(sent.data_.size).isEqualTo(0)
        } finally {
            client.stop()
        }
    }

    @Test
    fun theNewFramesAreNeverCountedAsIgnored() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            client.sendFileRead(FileRead(path = "/x"), 2_000L)
            client.sendOfflineDecode(OfflineDecodeRequest.Format.FORMAT_QMDL, flowOf(ByteArray(1).toByteString()), 2_000L) { }
            assertThat(client.stats.value.ignoredFrames).isEqualTo(0L)
        } finally {
            client.stop()
        }
    }
}
