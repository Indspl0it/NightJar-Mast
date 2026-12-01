package dev.nightjar.mast.app.wiring.recorder3

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.recorder.raw.RawFrameBridge
import dev.nightjar.mast.recorder.slice.QmdlBridge
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import nightjar.contract.v1.QmdlChunk
import nightjar.contract.v1.QmdlWindowRequest
import nightjar.contract.v1.RawFrameRead
import nightjar.contract.v1.RawFrameReadResult
import java.io.IOException

/**
 * The raw frame bridge port over the bridge client: each read goes to the bridge raw data ring.
 *
 * The client gives the request its own ID on the socket; the answer gets the copier's ID back, so
 * the copier can match it. A request that was not sent, or that got no answer, throws
 * [IOException]: the copier then tries again later.
 */
class BridgeRawFrameBridge(private val requests: BridgeRequests) : RawFrameBridge {
    override suspend fun read(request: RawFrameRead): RawFrameReadResult =
        when (val reply = requests.sendRawFrameRead(request, TIMEOUT_MS)) {
            is BridgeReply.Answered -> reply.value.copy(request_id = request.request_id)
            is BridgeReply.NotSent -> throw IOException("raw frame read not sent: ${reply.reason}")
            is BridgeReply.Unknown -> throw IOException("raw frame read not answered: ${reply.reason}")
        }

    companion object {
        /** Time limit of one read. The bridge answers from memory. */
        const val TIMEOUT_MS: Long = 10_000L
    }
}

/**
 * The modem log window bridge port over the bridge client: each window comes from the bridge raw
 * data ring, as the chunks of the vendor log file format.
 *
 * The chunks come in order with the slice writer's request ID. A request that was not sent, or
 * that got no complete answer, makes the flow throw [IOException]: the slice writer then counts a
 * failed fetch.
 */
class BridgeQmdlBridge(private val requests: BridgeRequests) : QmdlBridge {
    override fun window(request: QmdlWindowRequest): Flow<QmdlChunk> = flow {
        when (val reply = requests.sendQmdlWindow(request, TIMEOUT_MS)) {
            is BridgeReply.Answered -> reply.value.forEach { emit(it.copy(request_id = request.request_id)) }
            is BridgeReply.NotSent -> throw IOException("modem log window not sent: ${reply.reason}")
            is BridgeReply.Unknown -> throw IOException("modem log window not answered: ${reply.reason}")
        }
    }

    companion object {
        /** Time limit of one window. A full window is up to 64 MiB from memory. */
        const val TIMEOUT_MS: Long = 60_000L
    }
}
