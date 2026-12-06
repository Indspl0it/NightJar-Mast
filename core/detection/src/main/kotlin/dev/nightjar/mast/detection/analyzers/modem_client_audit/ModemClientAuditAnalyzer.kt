package dev.nightjar.mast.detection.analyzers.modem_client_audit

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ModemClientSeen
import nightjar.contract.v1.NormalizedEvent
import javax.inject.Inject

/**
 * Reports a process that opens a direct channel to the modem and is not on the allow-list of the
 * device profile.
 *
 * Input: [ModemClientSeen] from the root scan (QRTR sockets, DIAG and QMI device nodes, OEM radio
 * hook binder references) and from the LSPosed hook (RIL vendor commands sent for a calling UID).
 * The producer matches the executable path and the SELinux context against the profile list and
 * sets `allow_listed`, so this code holds no process names.
 *
 * - A client that is not allow-listed on a modem channel gives [REASON_CLIENT]. A RIL vendor
 *   command for a caller that is not allow-listed gives [REASON_RIL]. Both are information rows
 *   for the Device check list and never an alert: a phone with a generic profile has no full
 *   allow-list.
 * - The scan runs at events and never on a timer. One client (reason, UID and process name) gives at most one finding in
 *   [REPEAT_NS]. When the elapsed clock goes back (a reboot), the client is reported again.
 * - The table keeps at most [MAX_CLIENTS] clients. When it is full, the oldest entry goes first.
 *
 * A device-wide event reaches every SIM lane, so only the lane of the lowest SIM records it.
 */
class ModemClientAuditAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet<CapabilityId>(),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy {
        AnalyzerDescriptorYaml.decode(ModemClientAuditDescriptor.YAML)
    }

    override fun initialState(): ByteArray = ModemClientAuditState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val client = event.modem_client_seen ?: return AnalyzerStep.unchanged(state)
        if (!mine(event, ctx)) return AnalyzerStep.unchanged(state)
        if (rank(known(event.confidence)) < rank(MIN_CONFIDENCE)) return AnalyzerStep.unchanged(state)
        if (client.allow_listed) return AnalyzerStep.unchanged(state)
        val reason = reasonOf(client.channel) ?: return AnalyzerStep.unchanged(state)
        val process = client.process_name.trim().take(MAX_NAME)
        // A record with no process name and no PID names nothing that the user can act on.
        if (process.isEmpty() && client.pid <= 0) return AnalyzerStep.unchanged(state)

        val atNs = event.ts_elapsed_ns.coerceAtLeast(0L)
        val key = "$reason|${client.uid}|$process"
        val current = ModemClientAuditState.decode(state)
        val last = current.reported[key]
        if (last != null && atNs >= last && atNs - last < REPEAT_NS) return AnalyzerStep.unchanged(state)

        val next = current.record(key, atNs, MAX_CLIENTS)
        return AnalyzerStep(next.encode(), listOf(finding(ctx, event, reason, client, process)))
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    // The repeat time only gates the next event. No tick does work, so no state sets a deadline.
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun reasonOf(channel: ModemClientSeen.Channel): String? = when (channel) {
        ModemClientSeen.Channel.CHANNEL_AF_QIPCRTR,
        ModemClientSeen.Channel.CHANNEL_DIAG_NODE,
        ModemClientSeen.Channel.CHANNEL_QMI_NODE,
        ModemClientSeen.Channel.CHANNEL_OEM_HOOK,
        -> REASON_CLIENT
        ModemClientSeen.Channel.CHANNEL_RIL_VENDOR_CMD -> REASON_RIL
        else -> null
    }

    /**
     * An event of this SIM, or a device-wide event in the lane of the lowest SIM. When the other
     * SIM is not known, this lane is the only one.
     */
    private fun mine(event: NormalizedEvent, ctx: SimContext): Boolean = when (event.sim) {
        ctx.sim.index -> true
        DEVICE_SIM -> ctx.otherSim?.sim?.index?.let { it < 0 || it > ctx.sim.index } ?: true
        else -> false
    }

    private fun finding(
        ctx: SimContext,
        event: NormalizedEvent,
        reason: String,
        client: ModemClientSeen,
        process: String,
    ): Finding = Finding(
        analyzerId = ID,
        analyzerVersion = VERSION,
        // A device-wide event (SIM -1) is about the device, so the finding says so, not "SIM 1".
        sim = if (event.sim == DEVICE_SIM) SimSlot.DEVICE else ctx.sim,
        rawSeverity = RawSeverity.INFO,
        signalClass = SignalClass.WEAK,
        incidentType = IncidentType.DEVICE_INTEGRITY,
        reason = reason,
        signalKey = "$ID.$reason",
        phenomenon = "$ID.$reason",
        tags = listOfNotNull(
            UID_TAG + client.uid,
            process.takeIf { it.isNotEmpty() }?.let { PROCESS_TAG + it },
            client.pid.takeIf { it > 0 }?.let { PID_TAG + it },
            CHANNEL_TAG + client.channel.name.removePrefix("CHANNEL_").lowercase(),
        ),
        clusterKey = Finding.NO_CLUSTER,
        evidenceSeqs = listOf(event.seq),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = known(event.confidence),
        cellKey = ctx.cellKey,
        tsElapsedNs = event.ts_elapsed_ns.coerceAtLeast(0L),
        tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
    )

    private fun known(confidence: Confidence): Confidence =
        if (confidence == Confidence.CONFIDENCE_UNSPECIFIED) Confidence.CONFIDENCE_LOW else confidence

    companion object {
        const val ID: String = "modem_client_audit"
        const val VERSION: Int = 3
        const val REASON_CLIENT: String = "unexpected_modem_client"
        const val REASON_RIL: String = "unexpected_ril_caller"

        const val UID_TAG: String = "uid:"
        const val PROCESS_TAG: String = "process:"
        const val PID_TAG: String = "pid:"
        const val CHANNEL_TAG: String = "channel:"

        /** The same client is reported again after this time: 24 hours. */
        const val REPEAT_NS: Long = 24L * 3_600L * 1_000_000_000L

        /** The most clients that the table keeps. */
        const val MAX_CLIENTS: Int = 128

        /** The longest process name that the table and the tags keep. */
        const val MAX_NAME: Int = 253

        private const val DEVICE_SIM: Int = -1
        private val MIN_CONFIDENCE = Confidence.CONFIDENCE_MEDIUM
    }
}
