package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.replay.engine.ReplayInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.OfflineDecodeResult
import okio.ByteString
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class BridgeCaptureEventsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val received = mutableListOf<ByteString>()

    private fun events(sender: OfflineDecodeSender?, decodeCalls: MutableList<String> = mutableListOf()): BridgeCaptureEvents =
        BridgeCaptureEvents(
            folder = { File(tmp.root, "replay_decode") },
            decode = { path ->
                decodeCalls += path
                CommandOutcome.Unsupported
            },
            io = Dispatchers.Unconfined,
            newName = { "case" },
            offlineDecode = sender,
        )

    private fun okSender(parts: List<OfflineDecodeResult>) = OfflineDecodeSender { _, chunks, onResult ->
        chunks.collect { received += it }
        parts.forEach { onResult(it) }
        BridgeReply.Answered(parts.last())
    }

    @Test
    fun `the capture goes to the bridge in frames and the events come back as a delimited source`() = runBlocking {
        val parts = listOf(
            OfflineDecodeResult(events = listOf(NormalizedEvent(seq = 1L), NormalizedEvent(seq = 2L))),
            OfflineDecodeResult(events = listOf(NormalizedEvent(seq = 3L)), last = true),
        ).map { it.copy(status = ExtStatus.EXT_STATUS_OK) }
        val calls = mutableListOf<String>()
        val seen = events(okSender(parts), calls).withEvents({ ByteArrayInputStream(ByteArray(10) { 5 }) }) { source ->
            source.inputs().toList().filterIsInstance<ReplayInput.Event>().map { it.event.seq }
        }

        assertThat(seen).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(received.sumOf { it.size }).isEqualTo(10)
        assertThat(calls).isEmpty()
        assertThat(File(tmp.root, "replay_decode").listFiles().orEmpty()).isEmpty()
    }

    @Test
    fun `a bridge without the frame falls back to the file path`() = runBlocking {
        val calls = mutableListOf<String>()
        val sender = OfflineDecodeSender { _, chunks, _ ->
            chunks.collect { }
            BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)
        }
        val failure = runCatching {
            events(sender, calls).withEvents({ ByteArrayInputStream(ByteArray(4)) }) { }
        }.exceptionOrNull()

        assertThat(calls).hasSize(1)
        assertThat(failure).isInstanceOf(CaptureDecodeException::class.java)
        assertThat(File(tmp.root, "replay_decode").listFiles().orEmpty()).isEmpty()
    }

    @Test
    fun `an error part ends the decode with its code and leaves no file`() = runBlocking {
        val sender = OfflineDecodeSender { _, chunks, onResult ->
            chunks.collect { }
            val bad = OfflineDecodeResult(status = ExtStatus.EXT_STATUS_ERROR, error_code = "bad_frame")
            onResult(bad)
            BridgeReply.Answered(bad)
        }
        val failure = runCatching {
            events(sender).withEvents({ ByteArrayInputStream(ByteArray(4)) }) { }
        }.exceptionOrNull() as CaptureDecodeException

        assertThat(failure.reason).isEqualTo("bad_frame")
        assertThat(File(tmp.root, "replay_decode").listFiles().orEmpty()).isEmpty()
    }

    @Test
    fun `no answer from the bridge is a decode failure with the reason`() = runBlocking {
        val sender = OfflineDecodeSender { _, chunks, _ ->
            chunks.collect { }
            BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)
        }
        val failure = runCatching {
            events(sender).withEvents({ ByteArrayInputStream(ByteArray(4)) }) { }
        }.exceptionOrNull() as CaptureDecodeException

        assertThat(failure.reason).isEqualTo(BridgeReplyReasons.TIMEOUT)
    }
}
