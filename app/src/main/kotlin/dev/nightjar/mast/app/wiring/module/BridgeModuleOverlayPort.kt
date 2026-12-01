package dev.nightjar.mast.app.wiring.module

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.mechanisms.module.ModuleOverlayPort
import dev.nightjar.mast.enforcement.mechanisms.module.OverlayReply
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.ModuleRequest
import nightjar.contract.v1.ModuleResult

/**
 * [ModuleOverlayPort] over the bridge: one `ModuleRequest` of the overlay endpoint per call. A set
 * carries the edited keys; a clear carries no values. The bridge keeps the stock file, logs the
 * change in its mutation log and refuses keys that are not on its allow-list.
 */
class BridgeModuleOverlayPort(
    private val requests: () -> BridgeRequests,
    private val timeoutMs: Long = OVERLAY_TIMEOUT_MS,
) : ModuleOverlayPort {
    override suspend fun set(name: String, values: Map<String, String>, txn: TxnId): OverlayReply {
        if (values.isEmpty()) return OverlayReply.Refused(NO_VALUES)
        return send(request(name, values, txn))
    }

    override suspend fun clear(name: String, txn: TxnId): OverlayReply = send(request(name, emptyMap(), txn))

    private suspend fun send(request: ModuleRequest): OverlayReply =
        replyOf(requests().sendModule(request, timeoutMs))

    companion object {
        /** Longest wait for the bridge answer. The bridge reads and writes two small files. */
        const val OVERLAY_TIMEOUT_MS: Long = 10_000L

        private const val VERSION = 1
        private const val NO_VALUES = "no_values"
        private const val NO_MODULE = "no_module"
        private const val NOT_SENT = "not_sent"

        internal fun request(name: String, values: Map<String, String>, txn: TxnId): ModuleRequest = ModuleRequest(
            version = VERSION,
            txn_id = txn.value,
            endpoint = ModuleRequest.Endpoint.ENDPOINT_OVERLAY,
            name = name,
            values = values,
        )

        /** The [OverlayReply] of a bridge reply. Only `EXT_STATUS_OK` counts as done. */
        internal fun replyOf(reply: BridgeReply<ModuleResult>): OverlayReply = when (reply) {
            is BridgeReply.Answered -> resultOf(reply.value)
            // Nothing went out, so nothing changed.
            is BridgeReply.NotSent -> OverlayReply.Failed(NOT_SENT)
            is BridgeReply.Unknown -> OverlayReply.Unknown("the bridge did not answer")
        }

        private fun resultOf(result: ModuleResult): OverlayReply {
            val code = result.error_code.ifEmpty { result.status.name.removePrefix("EXT_STATUS_").lowercase() }
            if (!result.module_present) return OverlayReply.Unavailable(NO_MODULE)
            return when (result.status) {
                ExtStatus.EXT_STATUS_OK -> OverlayReply.Done(result.readback)
                ExtStatus.EXT_STATUS_UNSUPPORTED, ExtStatus.EXT_STATUS_NOT_FOUND -> OverlayReply.Unavailable(code)
                ExtStatus.EXT_STATUS_REFUSED,
                ExtStatus.EXT_STATUS_BUSY,
                -> OverlayReply.Refused(code)
                ExtStatus.EXT_STATUS_TIMEOUT, ExtStatus.EXT_STATUS_UNSPECIFIED -> OverlayReply.Unknown(code)
                else -> OverlayReply.Failed(code)
            }
        }
    }
}
