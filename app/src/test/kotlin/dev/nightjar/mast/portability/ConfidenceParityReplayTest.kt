package dev.nightjar.mast.portability

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.e2e.t5.BundledAnalyzers
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.SimContext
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
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.Source
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * An analyzer reads normalized events, not their source. The same security mode commands, once as
 * high-confidence events from the decoded air messages and once as medium-confidence events from
 * the modem message log, give the same finding reasons where the descriptor `min_confidence`
 * lets both sets through. Below the minimum, the runtime keeps the events from the analyzer.
 *
 * The analyzer is the bundled null cipher descriptor, compiled by the production compiler and run
 * by the production lane of one SIM. The guard context reads the three fields of the event that
 * the predicate names. All values are synthetic.
 */
class ConfidenceParityReplayTest {

    /** One security mode command of the fixture. [finding] is true when it selects no security. */
    private data class Command(
        val enc: CipherAlg,
        val int: IntegrityAlg,
        val anomaly: SecurityModeObserved.Anomaly,
        val finding: Boolean,
    )

    private val fixture: List<Command> = listOf(
        Command(CipherAlg.CIPHER_ALG_EEA2, IntegrityAlg.INTEGRITY_ALG_EIA2, NO_ANOMALY, finding = false),
        Command(CipherAlg.CIPHER_ALG_EEA0, IntegrityAlg.INTEGRITY_ALG_EIA2, NO_ANOMALY, finding = true),
        Command(CipherAlg.CIPHER_ALG_NEA2, IntegrityAlg.INTEGRITY_ALG_NIA0, NO_ANOMALY, finding = true),
        Command(CipherAlg.CIPHER_ALG_EEA2, IntegrityAlg.INTEGRITY_ALG_EIA2, SC_ZERO, finding = true),
        Command(CipherAlg.CIPHER_ALG_A5_0, IntegrityAlg.INTEGRITY_ALG_NOT_SIGNALLED, NO_ANOMALY, finding = true),
        Command(CipherAlg.CIPHER_ALG_EEA1, IntegrityAlg.INTEGRITY_ALG_EIA1, NO_ANOMALY, finding = false),
        // Nothing is known about this command, and unknown is not a finding.
        Command(CipherAlg.CIPHER_ALG_UNSPECIFIED, IntegrityAlg.INTEGRITY_ALG_UNSPECIFIED, UNKNOWN_ANOMALY, finding = false),
    )

    /** The fixture as events of one source and confidence. Sequence numbers start at 1. */
    private fun events(source: Source, confidence: Confidence): List<NormalizedEvent> =
        fixture.mapIndexed { index, command ->
            val number = index.toLong() + 1L
            NormalizedEvent(
                seq = number,
                ts_elapsed_ns = number * SECOND_NS,
                sim = SIM.index,
                source = source,
                confidence = confidence,
                backend = REPLAY_BACKEND,
                ts_wall_ms = BASE_WALL_MS + number * 1_000L,
                security_mode_observed = SecurityModeObserved(
                    layer = Layer.LAYER_AS,
                    net_type = NetType.NET_TYPE_LTE,
                    enc_alg = command.enc,
                    int_alg = command.int,
                    anomaly = command.anomaly,
                ),
            )
        }

    private val airSet: List<NormalizedEvent> get() = events(Source.SOURCE_OTA, Confidence.CONFIDENCE_HIGH)
    private val modemLogSet: List<NormalizedEvent> get() = events(Source.SOURCE_F3, Confidence.CONFIDENCE_MEDIUM)

    private fun descriptorText(): String = File(BundledAnalyzers.directory(), NULL_CIPHER_FILE).readText(Charsets.UTF_8)

    private fun compile(yaml: String): CompiledAnalyzer {
        val result = AnalyzerCompiler(SCHEMA).compile(AnalyzerDescriptorYaml.decode(yaml), NULL_CIPHER_FILE, emptyMap())
        if (result is CompileResult.Ok) return result.analyzer
        throw AssertionError("The null cipher descriptor did not compile: $result")
    }

    private fun lane(analyzer: CompiledAnalyzer): SimPipeline = SimPipeline(
        sim = SIM,
        config = SchedulerConfig(),
        factory = FindingFactory(),
        contexts = EventFieldContexts,
        clock = { 0L },
        wallClock = { BASE_WALL_MS },
        cpuClock = { 0L },
        healthSeq = AtomicLong(0L),
    ).also { it.updateActive(listOf(analyzer)) }

    /** Replays [events] through a new lane and returns each finding as its reason and evidence. */
    private fun replay(analyzer: CompiledAnalyzer, events: List<NormalizedEvent>): Pair<List<Pair<String, List<Long>>>, Long> {
        val lane = lane(analyzer)
        val findings = events.flatMap { lane.onEvents(listOf(it)).findings }
        val belowConfidence = lane.stats().analyzers.single().belowConfidence
        return findings.map { it.reason to it.evidenceSeqs } to belowConfidence
    }

    private val expectedSeqs: List<Long>
        get() = fixture.mapIndexedNotNull { index, command -> if (command.finding) index.toLong() + 1L else null }

    @Test
    fun `the bundled descriptor lets medium-confidence events through`() {
        assertThat(AnalyzerDescriptorYaml.decode(descriptorText()).minConfidence.name).isEqualTo("MEDIUM")
    }

    @Test
    fun `the modem log set gives the same finding reasons as the air message set`() {
        val analyzer = compile(descriptorText())
        val (air, airBelow) = replay(analyzer, airSet)
        val (modemLog, modemLogBelow) = replay(analyzer, modemLogSet)
        assertThat(air).isNotEmpty()
        assertThat(air.map { it.first }.distinct()).containsExactly(NULL_SECURITY)
        assertThat(air.map { it.second.last() }).containsExactlyElementsIn(expectedSeqs).inOrder()
        assertThat(modemLog).isEqualTo(air)
        assertThat(airBelow).isEqualTo(0L)
        assertThat(modemLogBelow).isEqualTo(0L)
    }

    @Test
    fun `events below the minimum confidence never reach the analyzer and are counted`() {
        val analyzer = compile(descriptorText())
        val (findings, below) = replay(analyzer, events(Source.SOURCE_F3, Confidence.CONFIDENCE_LOW))
        assertThat(findings).isEmpty()
        assertThat(below).isEqualTo(fixture.size.toLong())
        val (unknown, unknownBelow) = replay(analyzer, events(Source.SOURCE_F3, Confidence.CONFIDENCE_UNSPECIFIED))
        assertThat(unknown).isEmpty()
        assertThat(unknownBelow).isEqualTo(fixture.size.toLong())
    }

    @Test
    fun `with a high minimum confidence only the air message set gives findings`() {
        val text = descriptorText()
        check(MEDIUM_LINE.containsMatchIn(text)) { "The descriptor has no medium minimum confidence line." }
        val analyzer = compile(MEDIUM_LINE.replace(text, "min_confidence: HIGH"))
        val (air, _) = replay(analyzer, airSet)
        val (modemLog, modemLogBelow) = replay(analyzer, modemLogSet)
        assertThat(air.map { it.second.last() }).containsExactlyElementsIn(expectedSeqs).inOrder()
        assertThat(modemLog).isEmpty()
        assertThat(modemLogBelow).isEqualTo(fixture.size.toLong())
    }

    /** Reads `event.enc_alg`, `event.int_alg` and `event.anomaly`. No emergency, home network. */
    private object EventFieldContexts : AnalyzerContextSource {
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

    private companion object {
        val SIM = SimSlot(0)
        val NO_ANOMALY = SecurityModeObserved.Anomaly.ANOMALY_NONE
        val SC_ZERO = SecurityModeObserved.Anomaly.ANOMALY_SC_ZERO
        val UNKNOWN_ANOMALY = SecurityModeObserved.Anomaly.ANOMALY_UNSPECIFIED
        const val SECOND_NS = 1_000_000_000L
        const val BASE_WALL_MS = 1_700_000_000_000L
        const val REPLAY_BACKEND = "replay"
        const val NULL_CIPHER_FILE = "null-cipher.yaml"
        const val NULL_SECURITY = "null_security"
        val MEDIUM_LINE = Regex("(?m)^min_confidence: MEDIUM$")

        const val CIPHER_PREFIX = "CIPHER_ALG_"
        const val INTEGRITY_PREFIX = "INTEGRITY_ALG_"
        const val ANOMALY_PREFIX = "ANOMALY_"
        val ENC_ALG = listOf("enc_alg")
        val INT_ALG = listOf("int_alg")
        val ANOMALY = listOf("anomaly")

        /** The guard schema of the security mode event, from the contract enums. */
        val SCHEMA = MapGuardSchema(
            eventFields = mapOf(
                "SecurityModeObserved" to mapOf(
                    ENC_ALG to GuardType.Enum.fromProto("CipherAlg", CIPHER_PREFIX, CipherAlg.entries.map { it.name }),
                    INT_ALG to GuardType.Enum.fromProto("IntegrityAlg", INTEGRITY_PREFIX, IntegrityAlg.entries.map { it.name }),
                    ANOMALY to GuardType.Enum.fromProto(
                        "Anomaly",
                        ANOMALY_PREFIX,
                        SecurityModeObserved.Anomaly.entries.map { it.name },
                    ),
                ),
            ),
        )
    }
}
