package dev.nightjar.mast.correlation.signal

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerStrings
import dev.nightjar.mast.core.api.analyzer.descriptor.ChangelogEntry
import dev.nightjar.mast.core.api.analyzer.descriptor.MinConfidence
import dev.nightjar.mast.core.api.analyzer.descriptor.SignalMapping
import dev.nightjar.mast.core.api.analyzer.descriptor.SourceRef
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.Confidence

// Synthetic test data only. No real identifiers, no cells, no positions.

internal const val SECOND_NS: Long = 1_000_000_000L
internal const val MINUTE_NS: Long = 60 * SECOND_NS
private const val BASE_EPOCH_MS: Long = 1_700_000_000_000L

internal val SIM_0: SimSlot = SimSlot(0)
internal val SIM_1: SimSlot = SimSlot(1)

internal const val TO_GERAN: String = MergeConfig.DOWNGRADE_TO_GERAN
internal const val FAKE_BS: String = "cell.fake_base_station"
internal const val CLONED: String = "cell.cloned"
internal const val NULL_CIPHER: String = "cipher.null"

/** A descriptor with only the fields that the classifier reads set to test values. */
internal fun descriptor(
    id: String,
    version: Int = 1,
    signals: List<SignalMapping> = emptyList(),
    shorthandClass: SignalClass? = null,
    shorthandType: IncidentType? = null,
): AnalyzerDescriptor = AnalyzerDescriptor(
    id = id,
    version = version,
    featureId = id,
    kind = AnalyzerKind.CONSISTENCY,
    requires = CapabilityRequirement(),
    consumes = emptyList(),
    minConfidence = MinConfidence.MEDIUM,
    defaultEnabled = true,
    severityOut = listOf(RawSeverity.HIGH, RawSeverity.LOW, RawSeverity.INFO),
    gates = emptyList(),
    strings = AnalyzerStrings(title = StringRef("@string/test_title"), summary = StringRef("@string/test_summary")),
    sources = listOf(SourceRef("Synthetic test source")),
    changelog = listOf(ChangelogEntry(version, "2026-11-01", "Test version.")),
    signals = signals,
    signalClass = shorthandClass,
    incidentType = shorthandType,
    implementation = "kotlin:dev.nightjar.mast.detection.analyzers.test.TestAnalyzer",
)

/** A redirect to 2G seen in the modem log. Before security it is protocol proof. */
internal val REDIRECT_DOWNGRADE: AnalyzerDescriptor = descriptor(
    id = "redirect_downgrade",
    signals = listOf(
        // No class: the default of HIGH is strong.
        SignalMapping(key = "redirect_before_security", raw = RawSeverity.HIGH, incidentType = IncidentType.FORCED_2G),
        // A redirect to 2G after security is only medium.
        SignalMapping(
            key = "redirect_to_2g",
            raw = RawSeverity.HIGH,
            signalClass = SignalClass.MEDIUM,
            incidentType = IncidentType.FORCED_2G,
        ),
    ),
)

/** A drop to 2G seen by the framework. */
internal val NETWORK_TYPE_DROP: AnalyzerDescriptor = descriptor(
    id = "network_type_drop",
    signals = listOf(
        SignalMapping(key = "net_type_drop", raw = RawSeverity.LOW, incidentType = IncidentType.FORCED_2G),
        SignalMapping(key = "drop_info", raw = RawSeverity.INFO, incidentType = IncidentType.FORCED_2G),
    ),
)

internal val FAKE_BASE_STATION: AnalyzerDescriptor = descriptor(
    id = "fake_base_station",
    signals = listOf(
        SignalMapping(key = "fake_bs", raw = RawSeverity.HIGH, incidentType = IncidentType.UNTRUSTED_TOWER),
    ),
)

/** A cloned cell is strong even when the analyzer reports it as low. */
internal val CLONED_CELL: AnalyzerDescriptor = descriptor(
    id = "cloned_cell",
    version = 2,
    signals = listOf(
        SignalMapping(
            key = "clone_two_sites",
            raw = RawSeverity.LOW,
            signalClass = SignalClass.STRONG,
            incidentType = IncidentType.UNTRUSTED_TOWER,
        ),
    ),
)

/** A cell with no neighbours is only weak, even when the analyzer reports it as high. */
internal val LONESOME_CELL: AnalyzerDescriptor = descriptor(
    id = "lonesome_cell",
    signals = listOf(
        SignalMapping(
            key = "no_neighbours",
            raw = RawSeverity.HIGH,
            signalClass = SignalClass.WEAK,
            incidentType = IncidentType.UNTRUSTED_TOWER,
        ),
    ),
)

/** A Kotlin analyzer that gives the shorthand pair and no signals entries. */
internal val PAGING_RATE: AnalyzerDescriptor = descriptor(
    id = "paging_rate",
    shorthandClass = SignalClass.MEDIUM,
    shorthandType = IncidentType.LOCATION_REQUESTED,
)

internal val ALL_DESCRIPTORS: List<AnalyzerDescriptor> = listOf(
    REDIRECT_DOWNGRADE,
    NETWORK_TYPE_DROP,
    FAKE_BASE_STATION,
    CLONED_CELL,
    LONESOME_CELL,
    PAGING_RATE,
)

/**
 * A lookup by analyzer ID only. It ignores the version on purpose, so the tests can check that
 * the classifier compares the version itself.
 */
internal fun byIdLookup(descriptors: List<AnalyzerDescriptor> = ALL_DESCRIPTORS): DescriptorLookup {
    val byId = descriptors.associateBy { it.id }
    return DescriptorLookup { analyzerId, _ -> byId[analyzerId] }
}

internal val classifier: SignalClassifier = SignalClassifier(byIdLookup())

internal fun finding(
    analyzerId: String,
    reason: String,
    severity: RawSeverity,
    phenomenon: String,
    atNs: Long = 0L,
    sim: SimSlot = SIM_0,
    evidence: List<Long> = listOf(1L),
    version: Int = 1,
    incidentType: IncidentType = IncidentType.FORCED_2G,
    // The classifier never reads this value. The default is the weakest class on purpose.
    signalClass: SignalClass = SignalClass.CORROBORATION,
): Finding = Finding(
    analyzerId = analyzerId,
    analyzerVersion = version,
    sim = sim,
    rawSeverity = severity,
    signalClass = signalClass,
    incidentType = incidentType,
    reason = reason,
    signalKey = reason,
    phenomenon = phenomenon,
    tags = emptyList(),
    clusterKey = "from_analyzer",
    evidenceSeqs = evidence,
    gatesEvaluated = emptyList(),
    rateBased = false,
    confidence = Confidence.CONFIDENCE_HIGH,
    cellKey = null,
    tsElapsedNs = atNs,
    tsEpochMs = (BASE_EPOCH_MS + atNs / 1_000_000L).coerceAtLeast(0L),
)

/** A redirect before security, from the modem log: high, so strong. */
internal fun redirect(atNs: Long = 0L, sim: SimSlot = SIM_0, seq: Long = 1L): Finding = finding(
    analyzerId = "redirect_downgrade",
    reason = "redirect_before_security",
    severity = RawSeverity.HIGH,
    phenomenon = TO_GERAN,
    atNs = atNs,
    sim = sim,
    evidence = listOf(seq),
)

/** A drop to 2G, from the framework: low, so medium. */
internal fun netTypeDrop(atNs: Long = 0L, sim: SimSlot = SIM_0, seq: Long = 2L): Finding = finding(
    analyzerId = "network_type_drop",
    reason = "net_type_drop",
    severity = RawSeverity.LOW,
    phenomenon = TO_GERAN,
    atNs = atNs,
    sim = sim,
    evidence = listOf(seq),
)

/** A fake base station: high, so strong. */
internal fun fakeBs(atNs: Long = 0L, sim: SimSlot = SIM_0, seq: Long = 3L): Finding = finding(
    analyzerId = "fake_base_station",
    reason = "fake_bs",
    severity = RawSeverity.HIGH,
    phenomenon = FAKE_BS,
    atNs = atNs,
    sim = sim,
    evidence = listOf(seq),
    incidentType = IncidentType.UNTRUSTED_TOWER,
)

/** Paging over the expected rate: the shorthand gives medium. */
internal fun pagingRate(
    atNs: Long = 0L,
    sim: SimSlot = SIM_0,
    evidence: List<Long> = listOf(4L),
    phenomenon: String = "paging.rate_high",
): Finding = finding(
    analyzerId = "paging_rate",
    reason = "paging_rate_high",
    severity = RawSeverity.LOW,
    phenomenon = phenomenon,
    atNs = atNs,
    sim = sim,
    evidence = evidence,
    incidentType = IncidentType.LOCATION_REQUESTED,
)

/** Classifies [findings] with [classifier] and merges them with [merger]. */
internal fun signalsOf(
    vararg findings: Finding,
    merger: PhenomenonMerger = PhenomenonMerger(),
    timeKnown: Boolean = true,
): List<Signal> = merger.merge(findings.map(classifier::classify), timeKnown)
