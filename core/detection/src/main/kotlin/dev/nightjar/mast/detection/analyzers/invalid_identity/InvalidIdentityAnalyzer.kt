package dev.nightjar.mast.detection.analyzers.invalid_identity

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent

/**
 * Finds serving cells whose identity real networks do not use (see [CellIdentityCheck]): a
 * country code outside ITU-T E.212, the test network on a SIM that is not a test SIM, a reserved
 * area code, or a cell ID of 0 or above the range of its network type.
 *
 * - Only serving cells with a global identity are checked. A cell whose framework values were
 *   unavailable has no global identity in the contract and makes no finding.
 * - Each finding is weak (the descriptor sets the class): it never makes an incident alone.
 * - The same cell gives one finding per reason in [ReportedCells.REPORT_INTERVAL_NS]. All reasons
 *   share one phenomenon, so the verdict engine merges the findings of one cell.
 * - The state is the list of cells reported lately. A state that does not parse starts empty.
 *
 * The descriptor is the asset [ASSET]. The app binds this analyzer into the Kotlin analyzer map
 * under [ID] and gives [descriptorText], which reads that asset.
 *
 * @param descriptorText reads the descriptor YAML. Called once, when the runtime first reads the
 *   descriptor.
 */
class InvalidIdentityAnalyzer(private val descriptorText: () -> String) : Analyzer {

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = emptySet(),
    )

    // The loader reads the descriptor when it binds the analyzer. A read error must reach it as a
    // runtime exception, so that it rejects only this analyzer.
    override val descriptor: AnalyzerDescriptor by lazy {
        try {
            AnalyzerDescriptorYaml.decode(descriptorText())
        } catch (e: Exception) {
            val why = e.javaClass.simpleName
            throw IllegalStateException("The invalid identity descriptor cannot be read: $why", e)
        }
    }

    override fun initialState(): ByteArray = ReportedCells.EMPTY.encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val observed = event.cell_observed ?: return AnalyzerStep.unchanged(state)
        val cell = observed.cell
        if (!observed.serving || cell == null) return AnalyzerStep.unchanged(state)
        if (event.confidence == Confidence.CONFIDENCE_UNSPECIFIED) return AnalyzerStep.unchanged(state)
        val reason = CellIdentityCheck.reasonOf(cell, ctx.homePlmn) ?: return AnalyzerStep.unchanged(state)
        val cellText = cellTextOf(cell)
        val reported = ReportedCells.decode(state)
        if (reported.recentlyReported(cellText, reason, nowNs)) return AnalyzerStep.unchanged(state)
        val finding = Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.LOW,
            signalClass = SignalClass.WEAK,
            incidentType = IncidentType.UNTRUSTED_TOWER,
            reason = reason.key,
            signalKey = "$ID.${reason.key}",
            phenomenon = PHENOMENON,
            tags = emptyList(),
            clusterKey = cellText,
            evidenceSeqs = listOf(event.seq),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = event.confidence,
            cellKey = cell,
            tsElapsedNs = nowNs,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
        )
        return AnalyzerStep(reported.with(cellText, reason, nowNs).encode(), listOf(finding))
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep =
        AnalyzerStep.unchanged(state)

    /** The tick keeps the state as it is, so only an event has work. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    /**
     * The canonical key of [cell]. A cell that has no canonical key (a malformed country code or a
     * cell ID above the signed range, which are exactly the cells this analyzer reports) gets a key
     * of the same form with its raw values, cut to [ReportedCells.MAX_CELL_CHARS] characters.
     */
    private fun cellTextOf(cell: CellKey): String {
        val canonical = CellKeys.fromProto(cell)
        if (canonical != null && canonical.length <= ReportedCells.MAX_CELL_CHARS) return canonical
        val area = cell.tac_or_lac.toLong() and UINT32_MASK
        val plmn = "${cell.mcc.take(RAW_PART_CHARS)}-${cell.mnc.take(RAW_PART_CHARS)}"
        val raw = "${cell.net_type.name.lowercase()}:$plmn:$area:${java.lang.Long.toUnsignedString(cell.cell_id)}"
        return raw.take(ReportedCells.MAX_CELL_CHARS)
    }

    companion object {
        /** The descriptor ID and the Kotlin analyzer map key. */
        const val ID: String = "invalid_identity"

        /** The descriptor version. */
        const val VERSION: Int = 3

        /** The descriptor asset path. */
        const val ASSET: String = "analyzers/invalid-identity.yaml"

        /** The phenomenon of every finding: one cell with an identity real networks do not use. */
        const val PHENOMENON: String = "cell.invalid_identity"

        private const val UINT32_MASK: Long = 0xFFFF_FFFFL
        private const val RAW_PART_CHARS = 8
    }
}
