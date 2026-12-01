package dev.nightjar.mast.detection.analyzers.network_name_anomaly

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport
import dev.nightjar.mast.detection.analyzers.network_name_anomaly.NetworkNameAnomalyState.Companion.NONE
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetworkTimeObserved
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import javax.inject.Inject

/**
 * Checks the network names that the towers send.
 *
 * - [REASON_MALFORMED]: a full or short name of the serving cell with more than [MAX_NAME_CHARS]
 *   characters, control characters, a replacement character or a lone surrogate (an encoding
 *   error after decoding). From a modem source (modem log, modem indications, signalling) the
 *   raw length in octets is known: more than [MAX_NAME_OCTETS] octets is malformed too. The
 *   framework gives the UTF-8 length instead, so there only a name cut at [FRAMEWORK_CUT_BYTES]
 *   bytes counts (it had more than 64 characters). A time zone update that the producer marks
 *   as malformed, or with a name longer than [MAX_NAME_OCTETS] octets, counts as well. Invalid
 *   GSM 7-bit coding and an odd UCS-2 length are visible only to the producer, which sets the
 *   malformed flag.
 *
 * The odd network time and time zone reason is not here: the time-jump analyzer owns it.
 *
 * The same anomaly is reported once per [REPORT_HOLD_NS]. Events below MEDIUM confidence are
 * skipped. A time jump backwards forgets the recent reports.
 */
class NetworkNameAnomalyAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CapabilityId("obs.netname")),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(NetworkNameAnomalyDescriptor.YAML) }

    override fun initialState(): ByteArray = NetworkNameAnomalyState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val cell = event.cell_observed
        val time = event.network_time_observed
        if (cell == null && time == null) return AnalyzerStep.unchanged(state)
        val now = event.ts_elapsed_ns
        val decoded = NetworkNameAnomalyState.decode(state)
        val jumped = decoded.lastNs != NONE && now < decoded.lastNs
        val base = if (jumped) NetworkNameAnomalyState() else decoded
        val old = prune(base, now).copy(lastNs = now)
        if (AnalyzerSupport.rank(event.confidence) < AnalyzerSupport.RANK_MEDIUM) return AnalyzerStep(old.encode())
        return when {
            cell != null -> onCell(old, cell, event, ctx)
            time != null -> onTime(old, time, event, ctx)
            else -> AnalyzerStep(old.encode())
        }
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** The tick keeps the state as it is, so only an event has work. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun prune(s: NetworkNameAnomalyState, now: Long): NetworkNameAnomalyState {
        val reported = s.reported.filter { AnalyzerSupport.saturatingSub(now, it.atNs) <= REPORT_HOLD_NS }
        return if (reported.size == s.reported.size) s else s.copy(reported = reported)
    }

    private fun onCell(old: NetworkNameAnomalyState, observed: CellObserved, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        if (!observed.serving) return AnalyzerStep(old.encode())
        val key = observed.cell
        val plmn = key?.takeIf { AnalyzerSupport.hasValidPlmn(it.mcc, it.mnc) }?.let { "${it.mcc}-${it.mnc}" }
        val now = event.ts_elapsed_ns
        val long = observed.operator_long.trim()
        val short = observed.operator_short.trim()

        val malformedLength = malformedLength(long, short, observed.name_len, event.source)
        if (malformedLength != null) {
            val shown = long.ifEmpty { short }
            val reportKey = clip("name:${plmn.orEmpty()}:$malformedLength:${(long + "|" + short).hashCode()}")
            if (held(old, reportKey, now)) return AnalyzerStep(old.encode())
            val finding = finding(
                reason = REASON_MALFORMED,
                signalClass = SignalClass.MEDIUM,
                event = event,
                ctx = ctx,
                cell = key,
                tags = listOf("$ID.source.cell"),
                formatArgs = listOf(FindingFormatArg.Token(displayToken(shown)), FindingFormatArg.Count(malformedLength.toLong())),
            )
            return AnalyzerStep(remember(old, reportKey, now).encode(), listOf(finding))
        }
        return AnalyzerStep(old.encode())
    }

    private fun onTime(old: NetworkNameAnomalyState, time: NetworkTimeObserved, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        val now = event.ts_elapsed_ns
        var next = old
        val findings = ArrayList<Finding>()

        val nameLength = time.operator_name_len
        if (time.operator_name_malformed || nameLength > MAX_NAME_OCTETS) {
            val reportKey = "timename:$nameLength:${time.operator_name_malformed}"
            if (!held(next, reportKey, now)) {
                findings += finding(
                    reason = REASON_MALFORMED,
                    signalClass = SignalClass.MEDIUM,
                    event = event,
                    ctx = ctx,
                    cell = ctx.cellKey,
                    tags = listOf("$ID.source.time_update"),
                    formatArgs = listOf(FindingFormatArg.Token(UNKNOWN_NAME), FindingFormatArg.Count(nameLength.toLong().coerceIn(0L, FindingFormatArg.MAX_PLAIN_NUMBER))),
                )
                next = remember(next, reportKey, now)
            }
        }
        return AnalyzerStep(next.encode(), findings)
    }

    private fun held(s: NetworkNameAnomalyState, key: String, now: Long): Boolean =
        s.reported.any { it.key == key && AnalyzerSupport.saturatingSub(now, it.atNs) in 0 until REPORT_HOLD_NS }

    private fun remember(s: NetworkNameAnomalyState, key: String, now: Long): NetworkNameAnomalyState =
        s.copy(reported = (s.reported.filter { it.key != key } + Reported(key, now)).takeLast(NetworkNameAnomalyState.MAX_REPORTED))

    private fun finding(
        reason: String,
        signalClass: SignalClass,
        event: NormalizedEvent,
        ctx: SimContext,
        cell: CellKey?,
        tags: List<String>,
        formatArgs: List<FindingFormatArg>,
    ): Finding {
        val cellKey = cell ?: ctx.cellKey
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.LOW,
            signalClass = signalClass,
            incidentType = IncidentType.UNTRUSTED_TOWER,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = "$ID.$reason",
            tags = tags,
            clusterKey = AnalyzerSupport.clusterKeyOf(cellKey) ?: Finding.NO_CLUSTER,
            evidenceSeqs = listOf(event.seq),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = if (event.confidence == Confidence.CONFIDENCE_HIGH) Confidence.CONFIDENCE_HIGH else Confidence.CONFIDENCE_MEDIUM,
            cellKey = cellKey,
            tsElapsedNs = event.ts_elapsed_ns,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
            formatArgs = formatArgs,
        )
    }

    companion object {
        const val ID: String = "network_name_anomaly"
        const val VERSION: Int = 5
        const val REASON_MALFORMED: String = "network_name_malformed"

        /** A name with more characters than this is malformed. */
        const val MAX_NAME_CHARS: Int = 64

        /** A raw name with more octets than this is malformed. */
        const val MAX_NAME_OCTETS: Int = 128

        /** The framework producer cuts names at this many UTF-8 bytes; a cut name had more than 64 characters. */
        const val FRAMEWORK_CUT_BYTES: Int = 256

        /** The same name anomaly is reported once a day. */
        const val REPORT_HOLD_NS: Long = 24L * 3_600L * 1_000_000_000L

        /** The name shown when the event has no name text. */
        const val UNKNOWN_NAME: String = "unknown"

        private const val MAX_TOKEN_CHARS = 32
        private const val MAX_TOKEN_DIGIT_RUN = 4
        private const val MAX_KEY_CHARS = 150

        private val MODEM_SOURCES: Set<Source> = setOf(Source.SOURCE_F3, Source.SOURCE_QMI, Source.SOURCE_OTA, Source.SOURCE_HAL3)

        /**
         * The length to report when the names are malformed, or null when they are well formed.
         * [rawLength] is the length that the producer gave: octets from a modem [source], UTF-8
         * bytes from the framework.
         */
        internal fun malformedLength(long: String, short: String, rawLength: Int, source: Source): Int? {
            val chars = maxOf(long.codePointCount(0, long.length), short.codePointCount(0, short.length))
            val badText = hasBadCharacters(long) || hasBadCharacters(short)
            val modem = source in MODEM_SOURCES
            return when {
                modem && rawLength > MAX_NAME_OCTETS -> rawLength
                !modem && rawLength > FRAMEWORK_CUT_BYTES -> maxOf(chars, MAX_NAME_CHARS + 1)
                chars > MAX_NAME_CHARS -> chars
                badText -> chars
                else -> null
            }
        }

        /** True for a control character, a replacement character, a noncharacter or a lone surrogate. */
        internal fun hasBadCharacters(text: String): Boolean {
            var index = 0
            while (index < text.length) {
                val cp = text.codePointAt(index)
                val bad = Character.isISOControl(cp) ||
                    cp == REPLACEMENT_CHARACTER ||
                    cp == NONCHARACTER_FFFE ||
                    cp == NONCHARACTER_FFFF ||
                    (cp < Character.MIN_SUPPLEMENTARY_CODE_POINT && Character.isSurrogate(cp.toChar()))
                if (bad) return true
                index += Character.charCount(cp)
            }
            return false
        }

        /** [name] as a safe token for the detail text: letters and digits kept, the rest as `_`. */
        internal fun displayToken(name: String): String {
            val out = StringBuilder()
            var digits = 0
            for (ch in name) {
                if (out.length >= MAX_TOKEN_CHARS) break
                val c = when {
                    ch in '0'..'9' -> if (digits < MAX_TOKEN_DIGIT_RUN) ch else '_'
                    ch in 'a'..'z' || ch in 'A'..'Z' || ch == '-' || ch == '.' -> ch
                    else -> '_'
                }
                digits = if (c in '0'..'9') digits + 1 else 0
                out.append(c)
            }
            val token = out.toString().trim('_')
            return token.ifEmpty { UNKNOWN_NAME }
        }

        private fun clip(key: String): String = key.take(MAX_KEY_CHARS)

        private const val REPLACEMENT_CHARACTER = 0xFFFD
        private const val NONCHARACTER_FFFE = 0xFFFE
        private const val NONCHARACTER_FFFF = 0xFFFF
    }
}
