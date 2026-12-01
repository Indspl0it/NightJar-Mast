package dev.nightjar.mast.detection.analyzers.session_cipher_log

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
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SecurityModeObserved
import javax.inject.Inject

/**
 * Logs every security activation as an information record. It is a history only and makes no
 * alert: the null cipher and weaker 2G cipher detectors report a session with no encryption or
 * with a weaker cipher.
 *
 * - [REASON_SESSION]: an Info record for every security activation (a completed security mode
 *   command, a 2G ciphering state, a null cipher or integrity algorithm, a null marker line of the
 *   modem, or a known algorithm). An algorithm that the modem does not print is "not_reported";
 *   a 2G session with no algorithm is "on" or "off". The record is quiet during an emergency call,
 *   where null security is allowed.
 *
 * Rules for unknown data:
 * - The modem lines that refuse null security ("EIA0 not valid", "Null integrity is not valid",
 *   anomaly EIA0_REJECTED) and the capability replay check are not activations: no record.
 * - An unknown PLMN or an unknown wall clock time is never compared, so it never gives
 *   a [REASON_SESSION] record of a weaker session. A null session never becomes the best value of a key.
 * - A 2G "ciphering off" state with no cipher mode command is logged, not a null finding: no
 *   capture shows the off line during an active connection yet.
 */
class SessionCipherLogAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(
            CapabilityId("obs.rrc.security_mode"),
            CapabilityId("obs.nas.security_mode"),
            CapabilityId("obs.nas.cipher_alg"),
            CapabilityId("obs.gsm.cipher_state"),
            CapabilityId("obs.hal3.security_algorithms"),
        ),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy {
        AnalyzerDescriptorYaml.decode(SessionCipherLogDescriptor.YAML)
    }

    override fun initialState(): ByteArray = SessionCipherLogState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val old = SessionCipherLogState.decode(state)
        val security = event.security_mode_observed
        val cell = event.cell_observed
        return when {
            cell != null && cell.serving && cell.cell != null -> AnalyzerStep(old.copy(lastCell = cell.cell).encode())
            security != null -> onSecurity(old, security, event, ctx)
            else -> AnalyzerStep.unchanged(state)
        }
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** The tick keeps the state as it is, so only an event has work. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun onSecurity(
        old: SessionCipherLogState,
        mode: SecurityModeObserved,
        event: NormalizedEvent,
        ctx: SimContext,
    ): AnalyzerStep {
        if (mode.anomaly in NOT_AN_ACTIVATION) return AnalyzerStep(old.encode())
        val cell = old.lastCell ?: ctx.cellKey
        val net = mode.net_type.takeIf { it != NetType.NET_TYPE_UNSPECIFIED } ?: ctx.netType
        val session = Session(mode, event, ctx, cell, net)

        val isNull = NULL_MARKERS[mode.anomaly] != null || mode.enc_alg in NULL_CIPHERS || mode.int_alg in NULL_INTEGRITY
        if (isNull) return AnalyzerStep(old.encode(), listOf(session.logged()))

        val rank = RANK[mode.enc_alg]
        if (rank != null) return onRanked(old, session, rank)
        if (!isActivation(mode)) return AnalyzerStep(old.encode())
        return AnalyzerStep(old.encode(), listOf(session.logged()))
    }

    private fun onRanked(old: SessionCipherLogState, session: Session, rank: Int): AnalyzerStep {
        val event = session.event
        val wall = event.ts_wall_ms
        val key = plmnOf(session.cell, session.ctx)?.let { "$it/${netName(session.net)}" }
        if (key == null || wall <= 0L) return AnalyzerStep(old.encode(), listOf(session.logged()))

        // Only the last 30 days count. A best value from a later wall clock time (the clock was set
        // back) stays, because its age is not known to be more than 30 days.
        val fresh = old.best.filter { wall - it.wallMs <= WINDOW_MS }
        val prev = fresh.firstOrNull { it.key == key }
        // A weaker cipher than before is logged like any other session; the best value stays.
        if (prev != null && rank < prev.rank) return AnalyzerStep(old.copy(best = fresh).encode(), listOf(session.logged()))
        val entry = BestCipher(key, rank, session.mode.enc_alg.value, event.seq, wall)
        val updated = fresh.filter { it.key != key } + entry
        return AnalyzerStep(old.copy(best = updated.takeLast(MAX_KEYS)).encode(), listOf(session.logged()))
    }

    private fun isActivation(mode: SecurityModeObserved): Boolean =
        mode.accepted ||
            mode.ciphering_on != null ||
            mode.enc_alg !in UNKNOWN_CIPHERS ||
            mode.int_alg !in UNKNOWN_INTEGRITY

    /** One security event with the context it is judged in. */
    private inner class Session(
        val mode: SecurityModeObserved,
        val event: NormalizedEvent,
        val ctx: SimContext,
        val cell: CellKey?,
        val net: NetType?,
    ) {
        fun logged(): Finding {
            val enc = when {
                mode.enc_alg !in UNKNOWN_CIPHERS -> algName(mode.enc_alg)
                mode.ciphering_on == true -> "on"
                mode.ciphering_on == false -> "off"
                else -> NOT_REPORTED
            }
            val integrity = if (mode.int_alg in UNKNOWN_INTEGRITY) NOT_REPORTED else intName(mode.int_alg)
            val args = listOf(
                layerToken(mode.layer),
                netArg(net),
                FindingFormatArg.Token(enc),
                FindingFormatArg.Token(integrity),
            )
            return finding(REASON_SESSION, listOf(event.seq), args)
        }

        fun finding(reason: String, evidence: List<Long>, args: List<FindingFormatArg>): Finding {
            return Finding(
                analyzerId = ID,
                analyzerVersion = VERSION,
                sim = ctx.sim,
                rawSeverity = RawSeverity.INFO,
                signalClass = SignalClass.WEAK,
                incidentType = IncidentType.INFO_ONLY,
                reason = reason,
                signalKey = "$ID.$reason",
                phenomenon = PHENOMENON,
                tags = emptyList(),
                clusterKey = cell?.let { CellKeys.fromProto(it) } ?: Finding.NO_CLUSTER,
                evidenceSeqs = evidence,
                gatesEvaluated = emptyList(),
                rateBased = false,
                confidence = if (event.confidence == Confidence.CONFIDENCE_UNSPECIFIED) {
                    Confidence.CONFIDENCE_LOW
                } else {
                    event.confidence
                },
                cellKey = cell,
                tsElapsedNs = event.ts_elapsed_ns,
                tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
                formatArgs = args,
            )
        }
    }

    private fun plmnOf(cell: CellKey?, ctx: SimContext): String? {
        val mcc = cell?.mcc?.takeIf { it.isNotEmpty() }
        val mnc = cell?.mnc?.takeIf { it.isNotEmpty() }
        if (mcc != null && mnc != null) return "$mcc-$mnc"
        return ctx.servingPlmn?.let { "${it.mcc}-${it.mnc}" }
    }

    private fun netArg(net: NetType?): FindingFormatArg =
        if (net == null || net == NetType.NET_TYPE_UNSPECIFIED) {
            FindingFormatArg.Token(UNKNOWN)
        } else {
            FindingFormatArg.NetworkType(net)
        }

    private fun netName(net: NetType?): String = net?.name?.removePrefix("NET_TYPE_") ?: UNKNOWN

    private fun layerToken(layer: Layer): FindingFormatArg.Token =
        FindingFormatArg.Token(if (layer == Layer.LAYER_UNSPECIFIED) UNKNOWN else layer.name.removePrefix("LAYER_"))

    private fun algName(alg: CipherAlg?): String = alg?.name?.removePrefix("CIPHER_ALG_") ?: UNKNOWN

    private fun intName(alg: IntegrityAlg): String = alg.name.removePrefix("INTEGRITY_ALG_")

    companion object {
        const val ID: String = "session_cipher_log"
        const val VERSION: Int = 4
        const val REASON_SESSION: String = "session_logged"
        const val PHENOMENON: String = "session_cipher_log.cipher"

        /** The algorithm text when the modem does not print the algorithm. */
        const val NOT_REPORTED: String = "not_reported"
        private const val UNKNOWN = "unknown"

        /** How many PLMN and network type keys the analyzer keeps. */
        const val MAX_KEYS: Int = 64

        /** The window of the best value: 30 days. */
        const val WINDOW_MS: Long = 30L * 24L * 3_600L * 1_000L

        private val NOT_AN_ACTIVATION = setOf(
            SecurityModeObserved.Anomaly.ANOMALY_EIA0_REJECTED,
            SecurityModeObserved.Anomaly.ANOMALY_UE_CAP_REPLAY_MISMATCH,
        )

        private val NULL_MARKERS: Map<SecurityModeObserved.Anomaly, String> = mapOf(
            SecurityModeObserved.Anomaly.ANOMALY_SC_ZERO to "SC_ZERO",
            SecurityModeObserved.Anomaly.ANOMALY_INSECURE_A5_2 to "INSECURE_A5_2",
            SecurityModeObserved.Anomaly.ANOMALY_NULL_INT_AND_CIPH to "NULL_INT_AND_CIPH",
        )

        private val NULL_CIPHERS = setOf(
            CipherAlg.CIPHER_ALG_EEA0,
            CipherAlg.CIPHER_ALG_NEA0,
            CipherAlg.CIPHER_ALG_A5_0,
            CipherAlg.CIPHER_ALG_A5_2,
            CipherAlg.CIPHER_ALG_GEA0,
            CipherAlg.CIPHER_ALG_UEA0,
        )

        private val NULL_INTEGRITY = setOf(IntegrityAlg.INTEGRITY_ALG_EIA0, IntegrityAlg.INTEGRITY_ALG_NIA0)

        private val UNKNOWN_CIPHERS = setOf(CipherAlg.CIPHER_ALG_UNSPECIFIED, CipherAlg.CIPHER_ALG_NOT_SIGNALLED)

        private val UNKNOWN_INTEGRITY = setOf(
            IntegrityAlg.INTEGRITY_ALG_UNSPECIFIED,
            IntegrityAlg.INTEGRITY_ALG_NOT_SIGNALLED,
        )

        /**
         * The strength rank of a cipher for the best value of a network. The 4G and 5G ciphers
         * (EEA1, EEA2, EEA3 and NEA1, NEA2, NEA3) are equal: 3GPP gives them the same security
         * level and networks choose among them freely, so a move from one to another is not
         * weaker. Only A5/1 in 2G ranks lower.
         */
        private val RANK: Map<CipherAlg, Int> = mapOf(
            CipherAlg.CIPHER_ALG_EEA1 to 2,
            CipherAlg.CIPHER_ALG_NEA1 to 2,
            CipherAlg.CIPHER_ALG_A5_1 to 1,
            CipherAlg.CIPHER_ALG_EEA2 to 2,
            CipherAlg.CIPHER_ALG_EEA3 to 2,
            CipherAlg.CIPHER_ALG_NEA2 to 2,
            CipherAlg.CIPHER_ALG_NEA3 to 2,
            CipherAlg.CIPHER_ALG_A5_3 to 2,
            CipherAlg.CIPHER_ALG_A5_4 to 2,
        )
    }
}
