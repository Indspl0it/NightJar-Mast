package dev.nightjar.mast.detection.analyzers.weaker_2g_cipher

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SecurityModeObserved
import javax.inject.Inject

/**
 * Finds a network that uses a weaker cipher than it used before.
 *
 * - 2G: the strongest A5 cipher per PLMN and cell. Ranks A5/0 < A5/2 < A5/1 < A5/3 = A5/4. A
 *   lower rank than the strongest one seen before on the same cell gives [REASON_2G].
 * - 4G: the strongest EEA cipher per PLMN. Ranks EEA0 < EEA1 = EEA2 = EEA3. A lower rank than the
 *   strongest one seen before on the same PLMN gives [REASON_4G].
 * - A 2G cipher is compared only when the serving cell is a GSM cell. Another cell type means the
 *   2G cell is not known yet.
 * - 2G encryption on with an unknown algorithm is recorded and never gives a finding.
 * - Unknown algorithms (unspecified, not signalled, A5/5 to A5/7) and NEA, GEA and UEA are never
 *   ranked. An unknown cell or PLMN is never compared: unknown context never gives a finding.
 * - While Block 2G is on, the 2G branch is idle. An enforcement step never gives a finding.
 */
class Weaker2gCipherAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(
            CapabilityId("data.cell_history"),
            CapabilityId("obs.gsm.cipher_state"),
            CapabilityId("obs.rrc.security_mode"),
        ),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(Weaker2gCipherDescriptor.YAML) }

    override fun initialState(): ByteArray = Weaker2gCipherState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val old = Weaker2gCipherState.decode(state)
        val security = event.security_mode_observed
        val enforcement = event.enforcement_event
        val cell = event.cell_observed
        return when {
            enforcement != null -> AnalyzerStep(onEnforcement(old, enforcement).encode())
            cell != null && cell.serving && cell.cell != null -> AnalyzerStep(old.copy(lastCell = cell.cell).encode())
            security != null -> onSecurity(old, security, event, ctx)
            else -> AnalyzerStep.unchanged(state)
        }
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** No time-based work: only an event changes the state. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun onEnforcement(old: Weaker2gCipherState, step: EnforcementEvent): Weaker2gCipherState {
        if (step.feature_id != BLOCK_2G && step.action_id != BLOCK_2G) return old
        val on = when (step.phase) {
            EnforcementEvent.Phase.PHASE_APPLIED,
            EnforcementEvent.Phase.PHASE_VERIFIED,
            EnforcementEvent.Phase.PHASE_COMMITTED,
            -> true
            // A begin step changes nothing yet.
            EnforcementEvent.Phase.PHASE_BEGIN -> old.block2gOn
            // Reverted, aborted, failed, suspended, drift and unknown: the protection is not known to be on.
            else -> false
        }
        return old.copy(block2gOn = on)
    }

    private fun onSecurity(old: Weaker2gCipherState, mode: SecurityModeObserved, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        val alg = mode.enc_alg
        val rank2g = RANK_2G[alg]
        val rank4g = RANK_4G[alg]
        val cell = old.lastCell ?: ctx.cellKey
        return when {
            rank2g != null -> {
                if (old.block2gOn) return AnalyzerStep(old.encode())
                // A GSM cipher belongs to a GSM cell. While the serving cell is of another type (for
                // example LTE during a fallback for a call), the 2G cell is not known: no compare.
                val gsmCell = cell?.takeIf { it.net_type == NetType.NET_TYPE_GSM }
                val key = gsmCell?.let { CellKeys.fromProto(it) } ?: return AnalyzerStep(old.encode())
                compare(old, old.cells, key, rank2g, alg, event, ctx, gsmCell, REASON_2G) { s, list -> s.copy(cells = list.takeLast(MAX_CELLS)) }
            }
            rank4g != null -> {
                val key = plmnOf(cell, ctx) ?: return AnalyzerStep(old.encode())
                compare(old, old.plmns, key, rank4g, alg, event, ctx, cell, REASON_4G) { s, list -> s.copy(plmns = list.takeLast(MAX_PLMNS)) }
            }
            mode.ciphering_on == true && mode.net_type == NetType.NET_TYPE_GSM && !old.block2gOn ->
                AnalyzerStep(old.copy(unknown2gOnSeq = event.seq).encode())
            else -> AnalyzerStep(old.encode())
        }
    }

    private fun compare(
        old: Weaker2gCipherState,
        list: List<Strongest>,
        key: String,
        rank: Int,
        alg: CipherAlg,
        event: NormalizedEvent,
        ctx: SimContext,
        cell: CellKey?,
        reason: String,
        store: (Weaker2gCipherState, List<Strongest>) -> Weaker2gCipherState,
    ): AnalyzerStep {
        val prev = list.firstOrNull { it.key == key }
        if (prev != null && rank <= prev.rank) {
            if (rank == prev.rank) return AnalyzerStep(old.encode())
            val finding = finding(prev, alg, event, ctx, cell, reason)
            return AnalyzerStep(old.encode(), listOf(finding))
        }
        val updated = list.filter { it.key != key } + Strongest(key, rank, alg.value, event.seq)
        return AnalyzerStep(store(old, updated).encode())
    }

    private fun finding(prev: Strongest, now: CipherAlg, event: NormalizedEvent, ctx: SimContext, cell: CellKey?, reason: String): Finding {
        val before = CipherAlg.fromValue(prev.alg)
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.LOW,
            signalClass = SignalClass.MEDIUM,
            incidentType = IncidentType.ENCRYPTION_OFF,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = PHENOMENON,
            tags = emptyList(),
            clusterKey = cell?.let { CellKeys.fromProto(it) } ?: Finding.NO_CLUSTER,
            evidenceSeqs = listOf(prev.seq, event.seq).distinct(),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = if (event.confidence == Confidence.CONFIDENCE_UNSPECIFIED) Confidence.CONFIDENCE_LOW else event.confidence,
            cellKey = cell,
            tsElapsedNs = event.ts_elapsed_ns,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
            formatArgs = listOf(
                FindingFormatArg.Token(algName(before)),
                FindingFormatArg.Token(algName(now)),
            ),
        )
    }

    private fun plmnOf(cell: CellKey?, ctx: SimContext): String? {
        val mcc = cell?.mcc?.takeIf { it.isNotEmpty() }
        val mnc = cell?.mnc?.takeIf { it.isNotEmpty() }
        if (mcc != null && mnc != null) return "$mcc-$mnc"
        return ctx.servingPlmn?.let { "${it.mcc}-${it.mnc}" }
    }

    private fun algName(alg: CipherAlg?): String = alg?.name?.removePrefix("CIPHER_ALG_") ?: "UNKNOWN"

    companion object {
        const val ID: String = "weaker_2g_cipher"
        const val VERSION: Int = 4
        const val REASON_2G: String = "weaker_2g_cipher"
        const val REASON_4G: String = "weaker_4g_cipher"
        const val PHENOMENON: String = "weaker_2g_cipher.weaker_cipher"

        /** The feature and action ID of the Block 2G protection. */
        const val BLOCK_2G: String = "block_2g"

        /** How many 2G cells and 4G PLMNs the analyzer keeps. */
        const val MAX_CELLS: Int = 256
        const val MAX_PLMNS: Int = 64

        private val RANK_2G: Map<CipherAlg, Int> = mapOf(
            CipherAlg.CIPHER_ALG_A5_0 to 0,
            CipherAlg.CIPHER_ALG_A5_2 to 1,
            CipherAlg.CIPHER_ALG_A5_1 to 2,
            CipherAlg.CIPHER_ALG_A5_3 to 3,
            CipherAlg.CIPHER_ALG_A5_4 to 3,
        )

        // EEA1 (SNOW 3G), EEA2 (AES) and EEA3 (ZUC) are equal 128-bit algorithms: only EEA0 (no
        // ciphering) is weaker. Operators mix them between vendor areas. The common rank stays 2,
        // so a stored rank of an older version still compares correctly.
        private val RANK_4G: Map<CipherAlg, Int> = mapOf(
            CipherAlg.CIPHER_ALG_EEA0 to 0,
            CipherAlg.CIPHER_ALG_EEA1 to 2,
            CipherAlg.CIPHER_ALG_EEA2 to 2,
            CipherAlg.CIPHER_ALG_EEA3 to 2,
        )
    }
}
