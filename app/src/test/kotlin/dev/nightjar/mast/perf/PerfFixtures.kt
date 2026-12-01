package dev.nightjar.mast.perf

import dev.nightjar.mast.app.e2e.t5.BundledAnalyzers
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.correlation.group.GroupingUpdate
import dev.nightjar.mast.correlation.group.IncidentGrouper
import dev.nightjar.mast.correlation.group.ServingFixSource
import dev.nightjar.mast.correlation.group.TowerClusterer
import dev.nightjar.mast.correlation.signal.DescriptorLookup
import dev.nightjar.mast.correlation.signal.PhenomenonMerger
import dev.nightjar.mast.correlation.signal.SignalClassifier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.dsl.GuardType
import dev.nightjar.mast.detection.dsl.GuardValue
import dev.nightjar.mast.detection.dsl.MapGuardSchema
import dev.nightjar.mast.detection.runtime.compile.AnalyzerCompiler
import dev.nightjar.mast.detection.runtime.compile.CompileResult
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.exec.AnalyzerContextSource
import dev.nightjar.mast.detection.runtime.exec.FindingFactory
import dev.nightjar.mast.detection.runtime.exec.SchedulerConfig
import dev.nightjar.mast.detection.runtime.exec.SimPipeline
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.Source
import java.io.File
import java.util.concurrent.atomic.AtomicLong

// Synthetic test data only: test network 001-01, made-up cell IDs, no identities, no positions.

/** The event stream of the benchmarks: two SIMs, the decoded modem log rate, a rare null cipher. */
internal object PerfEvents {
    /** The events that each benchmark processes. */
    const val COUNT: Int = 100_000

    /** The SIMs of the stream. Event i belongs to SIM i % SIMS. */
    const val SIMS: Int = 2

    /** One event in this many is a cell report that the analyzer does not consume. */
    private const val CELL_EVERY = 4

    /** One security mode command in this many selects no ciphering. */
    private const val NULL_CIPHER_EVERY = 997

    private const val CELLS = 32
    private const val FIRST_CELL_ID = 256L
    private const val BASE_WALL_MS = 1_700_000_000_000L
    private const val NANOS_PER_MILLI = 1_000_000L

    /** The events of the stream with index [from] (inclusive) to [to] (exclusive), times from [baseNs]. */
    fun range(from: Int, to: Int, baseNs: Long, stepNs: Long): List<NormalizedEvent> =
        (from until to).map { event(it, baseNs + it.toLong() * stepNs) }

    /** The whole stream, with event i at [stepNs] times i. */
    fun all(stepNs: Long = 1_000_000L): List<NormalizedEvent> = range(0, COUNT, 0L, stepNs)

    /** True when event [index] is a security mode command that selects no ciphering. */
    fun isNullCipher(index: Int): Boolean = index % CELL_EVERY != 0 && index % NULL_CIPHER_EVERY == 0

    /** The number of null cipher commands in the whole stream. */
    val nullCipherCount: Int by lazy { (0 until COUNT).count(::isNullCipher) }

    /** The synthetic cell of event [index]. */
    fun cell(index: Int): CellKey = CellKey(
        net_type = NetType.NET_TYPE_LTE,
        mcc = "001",
        mnc = "01",
        tac_or_lac = 1,
        cell_id = FIRST_CELL_ID + (index % CELLS).toLong(),
    )

    private fun event(index: Int, tsNs: Long): NormalizedEvent {
        val envelope = NormalizedEvent(
            seq = index.toLong() / SIMS + 1L,
            ts_elapsed_ns = tsNs,
            sim = index % SIMS,
            source = Source.SOURCE_F3,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            backend = "perf",
            ts_wall_ms = BASE_WALL_MS + tsNs / NANOS_PER_MILLI,
        )
        if (index % CELL_EVERY == 0) return envelope.copy(cell_observed = CellObserved(cell = cell(index), serving = true))
        val nullCipher = isNullCipher(index)
        return envelope.copy(
            security_mode_observed = SecurityModeObserved(
                layer = Layer.LAYER_AS,
                net_type = NetType.NET_TYPE_LTE,
                enc_alg = if (nullCipher) CipherAlg.CIPHER_ALG_EEA0 else CipherAlg.CIPHER_ALG_EEA2,
                int_alg = IntegrityAlg.INTEGRITY_ALG_EIA2,
                anomaly = SecurityModeObserved.Anomaly.ANOMALY_NONE,
            ),
        )
    }
}

/**
 * The bundled null cipher analyzer, compiled by the production compiler, and the lanes that run
 * it. The guard context reads the three fields of the security mode event that the predicate
 * names.
 */
internal object NullCipherAnalyzer {
    private const val FILE = "null-cipher.yaml"
    private const val CIPHER_PREFIX = "CIPHER_ALG_"
    private const val INTEGRITY_PREFIX = "INTEGRITY_ALG_"
    private const val ANOMALY_PREFIX = "ANOMALY_"
    private val ENC_ALG = listOf("enc_alg")
    private val INT_ALG = listOf("int_alg")
    private val ANOMALY = listOf("anomaly")

    private val schema = MapGuardSchema(
        eventFields = mapOf(
            "SecurityModeObserved" to mapOf(
                ENC_ALG to GuardType.Enum.fromProto("CipherAlg", CIPHER_PREFIX, CipherAlg.entries.map { it.name }),
                INT_ALG to GuardType.Enum.fromProto("IntegrityAlg", INTEGRITY_PREFIX, IntegrityAlg.entries.map { it.name }),
                ANOMALY to GuardType.Enum.fromProto("Anomaly", ANOMALY_PREFIX, SecurityModeObserved.Anomaly.entries.map { it.name }),
            ),
        ),
    )

    /** The bundled descriptor. */
    val descriptor: AnalyzerDescriptor by lazy { BundledAnalyzers.byId("null_cipher") }

    /** The compiled analyzer. One instance is enough: a lane keeps the state, not the analyzer. */
    val compiled: CompiledAnalyzer by lazy {
        val text = File(BundledAnalyzers.directory(), FILE).readText(Charsets.UTF_8)
        val decoded = AnalyzerDescriptorYaml.decode(text)
        val result = AnalyzerCompiler(schema).compile(decoded, FILE, emptyMap())
        if (result is CompileResult.Ok) result.analyzer else throw AssertionError("$FILE did not compile: $result")
    }

    /** A new lane for SIM [sim] with the analyzer active. */
    fun lane(sim: Int): SimPipeline = SimPipeline(
        sim = SimSlot(sim),
        config = SchedulerConfig(),
        factory = FindingFactory(),
        contexts = Contexts,
        clock = { System.nanoTime() },
        wallClock = { System.currentTimeMillis() },
        cpuClock = { 0L },
        healthSeq = AtomicLong(0L),
    ).also { it.updateActive(listOf(compiled)) }

    private object Contexts : AnalyzerContextSource {
        override fun simContext(sim: SimSlot): SimContext? = null

        override fun guardContext(event: NormalizedEvent?, sim: SimSlot, simContext: SimContext?): GuardContext {
            val command = event?.security_mode_observed ?: return GuardContext.NOTHING_KNOWN
            return object : GuardContext {
                override fun eventField(path: List<String>): GuardValue = when (path) {
                    ENC_ALG -> GuardValue.ofProtoEnum(command.enc_alg.name, CIPHER_PREFIX)
                    INT_ALG -> GuardValue.ofProtoEnum(command.int_alg.name, INTEGRITY_PREFIX)
                    ANOMALY -> GuardValue.ofProtoEnum(command.anomaly.name, ANOMALY_PREFIX)
                    else -> GuardValue.Unknown
                }

                override fun attachWindow(): Boolean = false

                override fun homeNetwork(): Boolean = true

                override fun roaming(): Boolean = false
            }
        }
    }
}

/**
 * The correlator stage: the signal classifier, the incident grouper and the phenomenon merger.
 * It is not thread-safe as a whole; one caller feeds it.
 */
internal class CorrelatorStage {
    private var nowNs = 0L
    private val classifier = SignalClassifier(
        DescriptorLookup { id, version ->
            NullCipherAnalyzer.descriptor.takeIf { it.id == id && it.version == version }
        },
    )
    private val grouper = IncidentGrouper(TowerClusterer(ServingFixSource { emptyList() }), { nowNs })
    private val merger = PhenomenonMerger()

    /** The findings that the stage took. */
    var findings: Long = 0L
        private set

    /** The signals that the merger made from closed groups. */
    var signals: Long = 0L
        private set

    /** Classifies and groups [finding], and merges every group that closed. */
    fun accept(finding: Finding) {
        if (finding.tsElapsedNs > nowNs) nowNs = finding.tsElapsedNs
        classifier.classify(finding)
        val update: GroupingUpdate = grouper.accept(finding)
        for (group in update.closed) signals += merger.mergeGroup(group, classifier).size
        findings++
    }

    /** Closes every open group, as at the end of a replay, and merges it. */
    fun finish() {
        nowNs = Long.MAX_VALUE / 2
        for (group in grouper.closeIdle()) signals += merger.mergeGroup(group, classifier).size
    }
}

/** Findings of the null cipher analyzer, as the lane makes them, on many cells of two SIMs. */
internal object PerfFindings {
    private const val STEP_NS = 5_000_000L
    private const val BASE_EPOCH_MS = 1_700_000_000_000L
    private const val NANOS_PER_MILLI = 1_000_000L

    /** [PerfEvents.COUNT] findings, one each [STEP_NS], times rising. */
    val all: List<Finding> by lazy {
        val descriptor = NullCipherAnalyzer.descriptor
        List(PerfEvents.COUNT) { index ->
            val atNs = index.toLong() * STEP_NS
            Finding(
                analyzerId = descriptor.id,
                analyzerVersion = descriptor.version,
                sim = SimSlot(index % PerfEvents.SIMS),
                rawSeverity = RawSeverity.HIGH,
                signalClass = SignalClass.STRONG,
                incidentType = IncidentType.ENCRYPTION_OFF,
                reason = "null_security",
                signalKey = "null_security",
                phenomenon = "null_security",
                tags = emptyList(),
                clusterKey = "from_analyzer",
                evidenceSeqs = listOf(index.toLong() + 1L),
                gatesEvaluated = emptyList(),
                rateBased = false,
                confidence = Confidence.CONFIDENCE_MEDIUM,
                cellKey = PerfEvents.cell(index),
                tsElapsedNs = atNs,
                tsEpochMs = BASE_EPOCH_MS + atNs / NANOS_PER_MILLI,
            )
        }
    }
}
