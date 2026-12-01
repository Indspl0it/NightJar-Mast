package dev.nightjar.mast.replay.pipeline.correlation

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerStrings
import dev.nightjar.mast.core.api.analyzer.descriptor.ChangelogEntry
import dev.nightjar.mast.core.api.analyzer.descriptor.MinConfidence
import dev.nightjar.mast.core.api.analyzer.descriptor.SourceRef
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.correlation.signal.DescriptorLookup
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence

// Synthetic test data only: test network 001-01, no real cells or positions.

internal const val PIPELINE_BASE_EPOCH_MS: Long = 1_700_000_000_000L
internal const val TEST_ANALYZER: String = "test_rate"
internal const val TEST_METRIC: String = "identity_exposure_per_connection"
internal val TEST_SIM: SimSlot = SimSlot(0)
internal val TEST_CELL: CellKey = CellKey(mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 1)

/** A strong rate analyzer whose baseline metric is [TEST_METRIC]. Only the fields the correlator reads matter. */
internal val TEST_DESCRIPTOR: AnalyzerDescriptor = AnalyzerDescriptor(
    id = TEST_ANALYZER,
    version = 1,
    featureId = TEST_ANALYZER,
    kind = AnalyzerKind.CONSISTENCY,
    requires = CapabilityRequirement(),
    consumes = emptyList(),
    minConfidence = MinConfidence.MEDIUM,
    defaultEnabled = true,
    severityOut = listOf(RawSeverity.HIGH, RawSeverity.LOW, RawSeverity.INFO),
    gates = emptyList(),
    strings = AnalyzerStrings(title = StringRef("@string/test_title"), summary = StringRef("@string/test_summary")),
    sources = listOf(SourceRef("Synthetic test source")),
    changelog = listOf(ChangelogEntry(1, "2026-11-01", "Test version.")),
    signals = emptyList(),
    signalClass = SignalClass.STRONG,
    incidentType = IncidentType.SIM_ID_REQUESTED,
    implementation = "kotlin:dev.nightjar.mast.detection.analyzers.test.TestAnalyzer",
    metric = TEST_METRIC,
)

/** Finds [TEST_DESCRIPTOR] by its ID; every other analyzer is not known. */
internal val TEST_LOOKUP: DescriptorLookup =
    DescriptorLookup { id, _ -> TEST_DESCRIPTOR.takeIf { id == TEST_ANALYZER } }

/** One finding of [TEST_ANALYZER] at [seq] seconds, with its own evidence and key. */
internal fun testFinding(seq: Long, rateBased: Boolean = true): Finding = Finding(
    analyzerId = TEST_ANALYZER,
    analyzerVersion = 1,
    sim = TEST_SIM,
    rawSeverity = RawSeverity.HIGH,
    signalClass = SignalClass.STRONG,
    incidentType = IncidentType.SIM_ID_REQUESTED,
    reason = "identity_exposure_ratio",
    signalKey = "identity_exposure_ratio",
    phenomenon = "test.rate",
    tags = emptyList(),
    clusterKey = "from_analyzer",
    evidenceSeqs = listOf(seq),
    gatesEvaluated = emptyList(),
    rateBased = rateBased,
    confidence = Confidence.CONFIDENCE_HIGH,
    cellKey = TEST_CELL,
    tsElapsedNs = seq * 1_000_000_000L,
    tsEpochMs = PIPELINE_BASE_EPOCH_MS + seq * 1_000L,
)
