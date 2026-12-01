package dev.nightjar.mast.backend.bridgeclient.command

import dev.nightjar.mast.dal.api.model.CommandOutcome
import nightjar.contract.v1.NetworkTypeGetResult
import nightjar.contract.v1.RemoteprocStateResult
import nightjar.contract.v1.RingStatsResult
import nightjar.contract.v1.SocketAuditResult
import java.io.IOException

/**
 * Typed readers for the result payloads of the four state commands: modem processor state, socket
 * audit, allowed network types and ring counters. Each gives null when the outcome is not
 * a success or the payload does not decode, so a caller never acts on a half-read answer.
 */
object BridgeProbeResults {
    /** The modem processors and their states. */
    fun remoteproc(outcome: CommandOutcome): RemoteprocStateResult? = decode(outcome, RemoteprocStateResult.ADAPTER::decode)

    /** The processes that hold modem sockets, and whether the list was cut. */
    fun socketAudit(outcome: CommandOutcome): SocketAuditResult? = decode(outcome, SocketAuditResult.ADAPTER::decode)

    /** The allowed network types of each SIM. */
    fun networkTypes(outcome: CommandOutcome): NetworkTypeGetResult? = decode(outcome, NetworkTypeGetResult.ADAPTER::decode)

    /** The ring buffer counters. */
    fun ringStats(outcome: CommandOutcome): RingStatsResult? = decode(outcome, RingStatsResult.ADAPTER::decode)

    private fun <T> decode(outcome: CommandOutcome, adapter: (ByteArray) -> T): T? {
        val success = outcome as? CommandOutcome.Success ?: return null
        return try {
            adapter(success.payload)
        } catch (_: IOException) {
            null
        }
    }
}
