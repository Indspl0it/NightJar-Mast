package dev.nightjar.mast.app.wiring.module

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.mechanisms.module.OverlayReply
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.ModuleRequest
import nightjar.contract.v1.ModuleResult
import org.junit.Test
import kotlin.test.assertEquals

class BridgeModuleOverlayPortTest {
    private fun answered(status: ExtStatus, present: Boolean = true, code: String = "") =
        BridgeReply.Answered(ModuleResult(status = status, module_present = present, error_code = code))

    @Test
    fun `a set request carries the overlay name, the values and the transaction`() {
        val request = BridgeModuleOverlayPort.request("gps_conf", mapOf("XTRA_SERVER_1" to "x"), TxnId(9))

        assertEquals(ModuleRequest.Endpoint.ENDPOINT_OVERLAY, request.endpoint)
        assertEquals("gps_conf", request.name)
        assertEquals(mapOf("XTRA_SERVER_1" to "x"), request.values)
        assertEquals(9L, request.txn_id)
        assertEquals(1, request.version)
    }

    @Test
    fun `only ok is done and a missing module or file is unavailable`() {
        val ok = BridgeReply.Answered(
            ModuleResult(
                status = ExtStatus.EXT_STATUS_OK,
                module_present = true,
                readback = mapOf("enabled" to "true"),
            ),
        )
        assertEquals(OverlayReply.Done(mapOf("enabled" to "true")), BridgeModuleOverlayPort.replyOf(ok))
        assertEquals(
            OverlayReply.Unavailable("no_module"),
            BridgeModuleOverlayPort.replyOf(answered(ExtStatus.EXT_STATUS_UNSUPPORTED, present = false)),
        )
        assertEquals(
            OverlayReply.Unavailable("target_not_found"),
            BridgeModuleOverlayPort.replyOf(answered(ExtStatus.EXT_STATUS_NOT_FOUND, code = "target_not_found")),
        )
    }

    @Test
    fun `refusals, failures and silence are told apart`() {
        assertEquals(
            OverlayReply.Refused("refused_by_bridge"),
            BridgeModuleOverlayPort.replyOf(answered(ExtStatus.EXT_STATUS_REFUSED, code = "refused_by_bridge")),
        )
        assertEquals(
            OverlayReply.Failed("write_failed"),
            BridgeModuleOverlayPort.replyOf(answered(ExtStatus.EXT_STATUS_ERROR, code = "write_failed")),
        )
        assertEquals(
            OverlayReply.Unknown("timeout"),
            BridgeModuleOverlayPort.replyOf(answered(ExtStatus.EXT_STATUS_TIMEOUT)),
        )
        assertEquals(
            OverlayReply.Failed("not_sent"),
            BridgeModuleOverlayPort.replyOf(BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)),
        )
        assertEquals(
            OverlayReply.Unknown("the bridge did not answer"),
            BridgeModuleOverlayPort.replyOf(BridgeReply.Unknown("lost")),
        )
    }
}
