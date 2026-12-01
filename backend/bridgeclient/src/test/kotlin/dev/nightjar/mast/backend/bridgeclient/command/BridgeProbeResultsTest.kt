package dev.nightjar.mast.backend.bridgeclient.command

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.CommandOutcome
import nightjar.contract.v1.NetworkTypeGetResult
import nightjar.contract.v1.RemoteprocStateResult
import nightjar.contract.v1.RingStatsResult
import nightjar.contract.v1.SocketAuditResult
import org.junit.Test

class BridgeProbeResultsTest {
    @Test
    fun eachStateResultDecodesFromItsPayload() {
        val remoteproc = RemoteprocStateResult(procs = listOf(RemoteprocStateResult.Proc(name = "modem", state = "running")))
        assertThat(
            BridgeProbeResults.remoteproc(CommandOutcome.Success(RemoteprocStateResult.ADAPTER.encode(remoteproc))),
        ).isEqualTo(remoteproc)

        val audit = SocketAuditResult(
            holders = listOf(SocketAuditResult.Holder(uid = 1000, pid = 12, process = "rild", socket = "qrtr")),
            truncated = true,
        )
        assertThat(BridgeProbeResults.socketAudit(CommandOutcome.Success(SocketAuditResult.ADAPTER.encode(audit))))
            .isEqualTo(audit)

        val types = NetworkTypeGetResult(sims = listOf(NetworkTypeGetResult.Sim(sim = 0, user_bitmask = 7L, user_known = true)))
        assertThat(BridgeProbeResults.networkTypes(CommandOutcome.Success(NetworkTypeGetResult.ADAPTER.encode(types))))
            .isEqualTo(types)

        val ring = RingStatsResult(capacity_bytes = 100L, used_bytes = 40L, fill_pct = 40, events_total = 9L)
        assertThat(BridgeProbeResults.ringStats(CommandOutcome.Success(RingStatsResult.ADAPTER.encode(ring)))).isEqualTo(ring)
    }

    @Test
    fun anOutcomeThatIsNotASuccessGivesNull() {
        assertThat(BridgeProbeResults.remoteproc(CommandOutcome.Timeout)).isNull()
    }

    @Test
    fun aPayloadThatDoesNotDecodeGivesNull() {
        // A length-delimited field that claims more bytes than the payload holds.
        val broken = byteArrayOf(0x0A, 0x7F, 0x01)
        assertThat(BridgeProbeResults.socketAudit(CommandOutcome.Success(broken))).isNull()
    }
}
