package dev.nightjar.mast.app.wiring.correlation

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerStrings
import dev.nightjar.mast.core.api.analyzer.descriptor.ChangelogEntry
import dev.nightjar.mast.core.api.analyzer.descriptor.MinConfidence
import dev.nightjar.mast.core.api.analyzer.descriptor.SignalMapping
import dev.nightjar.mast.core.api.analyzer.descriptor.SourceRef
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.correlation.types.CardFile
import dev.nightjar.mast.correlation.types.IncidentTypeCard
import dev.nightjar.mast.correlation.types.IncidentTypeCardLoader
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.replay.pipeline.correlation.CorrelationInputs
import dev.nightjar.mast.replay.pipeline.correlation.DescriptorIndex
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import nightjar.contract.v1.Confidence

// Synthetic test data only: test network 001-01, no real identifiers or positions.

internal const val MINUTE_NS: Long = 60_000_000_000L
internal const val BASE_EPOCH_MS: Long = 1_700_000_000_000L
internal const val CELL_A: String = "lte:001-01:1:25601"
internal val SIM_0: SimSlot = SimSlot(0)

internal fun descriptor(id: String, signals: List<SignalMapping>): AnalyzerDescriptor = AnalyzerDescriptor(
    id = id,
    version = 1,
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
    changelog = listOf(ChangelogEntry(1, "2026-11-01", "Test version.")),
    signals = signals,
    implementation = "kotlin:dev.nightjar.mast.detection.analyzers.test.TestAnalyzer",
)

internal val NULL_CIPHER: AnalyzerDescriptor = descriptor(
    "null_cipher",
    listOf(SignalMapping(key = "null_security", raw = RawSeverity.HIGH, incidentType = IncidentType.ENCRYPTION_OFF)),
)

internal val IDENTITY: AnalyzerDescriptor = descriptor(
    "identity_request",
    listOf(
        SignalMapping(key = "imsi_pre_security", raw = RawSeverity.HIGH, incidentType = IncidentType.SIM_ID_REQUESTED),
    ),
)

internal val TEST_INPUTS: CorrelationInputs by lazy {
    CorrelationInputs(DescriptorIndex.of(listOf(NULL_CIPHER, IDENTITY)), testCards())
}

internal fun testCards(): List<IncidentTypeCard> = IncidentTypeCardLoader.load(
    listOf(
        card("encryption-switched-off", "encryption_off", "radio_kill_switch", "encryption_off: strong"),
        card("asked-for-sim-id", "sim_id_asked", "none", "sim_id_asked: strong", "encryption_off: strong"),
    ),
).also { require(it.errors.isEmpty()) { "Test cards must load: ${it.errors}" } }.cards

private fun card(id: String, type: String, action: String, vararg feeds: String): CardFile {
    val key = id.replace('-', '_')
    val text = buildString {
        appendLine("id: $id")
        appendLine("type: $type")
        appendLine("title: incident_type_${key}_title")
        appendLine("harmless: incident_type_${key}_harmless")
        appendLine("action: incident_type_${key}_action")
        appendLine("default_action: $action")
        appendLine("feeds:")
        feeds.forEach { appendLine("  - $it") }
    }
    return CardFile("$id.yaml", text)
}

/** One finding of [analyzer] with [reason] at [minute] on cell A. */
internal fun finding(
    analyzer: String,
    reason: String,
    minute: Long,
    gates: List<GateResult> = emptyList(),
    type: IncidentType = IncidentType.ENCRYPTION_OFF,
): Finding = Finding(
    analyzerId = analyzer,
    analyzerVersion = 1,
    sim = SIM_0,
    rawSeverity = RawSeverity.HIGH,
    signalClass = SignalClass.STRONG,
    incidentType = type,
    reason = reason,
    signalKey = "$analyzer.$reason",
    phenomenon = "$analyzer.$reason",
    tags = emptyList(),
    clusterKey = "from_analyzer",
    evidenceSeqs = listOf(minute + 1),
    gatesEvaluated = gates,
    rateBased = false,
    confidence = Confidence.CONFIDENCE_HIGH,
    cellKey = requireNotNull(CellKeys.toProto(CELL_A)),
    tsElapsedNs = minute * MINUTE_NS,
    tsEpochMs = BASE_EPOCH_MS + minute * 60_000L,
)

internal fun nullCipher(minute: Long, gates: List<GateResult> = emptyList()): Finding =
    finding("null_cipher", "null_security", minute, gates)

internal fun identityRequest(minute: Long, gates: List<GateResult> = emptyList()): Finding =
    finding("identity_request", "imsi_pre_security", minute, gates, IncidentType.SIM_ID_REQUESTED)

/** An in-memory incident store with the ID rule of the interface. */
internal class MemoryIncidentStore : IncidentStore {
    private val rows = MutableStateFlow<Map<Long, Incident>>(emptyMap())
    private var nextId = 1L

    val all: List<Incident> get() = rows.value.values.sortedBy { it.id.value }

    override suspend fun upsert(incident: Incident): IncidentId {
        val id = if (incident.id.value == 0L) nextId++ else incident.id.value
        rows.value = rows.value + (id to incident.copy(id = IncidentId(id)))
        return IncidentId(id)
    }

    override suspend fun addFindings(id: IncidentId, findings: List<Finding>) {
        val current = rows.value[id.value] ?: return
        rows.value = rows.value + (id.value to current.copy(signals = current.signals + findings))
    }

    override suspend fun get(id: IncidentId): Incident? = rows.value[id.value]

    override fun observeOpen(): Flow<List<Incident>> = rows.map { map -> map.values.filter { it.open } }

    override suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident> =
        rows.value.values.filter { it.startEpochMs in fromMs..toMs }.sortedByDescending { it.startEpochMs }.take(limit)

    override suspend fun markReviewed(id: IncidentId) {
        val current = rows.value[id.value] ?: return
        rows.value = rows.value + (id.value to current.copy(reviewed = true))
    }

    override suspend fun setUserVerdict(id: IncidentId, verdict: UserVerdict) {
        val current = rows.value[id.value] ?: return
        rows.value = rows.value + (id.value to current.copy(userVerdict = verdict))
    }
}
