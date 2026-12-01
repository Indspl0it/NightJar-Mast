package dev.nightjar.mast.correlation.incident

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.correlation.group.CloseReason
import dev.nightjar.mast.correlation.group.FindingGroup
import dev.nightjar.mast.correlation.signal.ClassifiedFinding
import dev.nightjar.mast.correlation.signal.MappingSource
import dev.nightjar.mast.correlation.signal.MappingStep
import dev.nightjar.mast.correlation.types.CardFile
import dev.nightjar.mast.correlation.types.IncidentTypeCardLoader
import dev.nightjar.mast.correlation.types.IncidentTypeSelector
import dev.nightjar.mast.correlation.verdict.verdictFinding
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

internal val SIM_0: SimSlot = SimSlot(0)
internal val SIM_1: SimSlot = SimSlot(1)

internal const val CLUSTER_X: String = "lte:001-01:100"
internal const val CLUSTER_Y: String = "lte:001-01:200"

/** 14:00 on the test day, in wall-clock milliseconds. */
internal const val BASE_MS: Long = 1_700_000_000_000L
internal const val MINUTE_MS: Long = 60_000L

/** Wall-clock milliseconds of 14:[minute]. Minutes above 59 run on past 15:00. */
internal fun at(minute: Int): Long = BASE_MS + minute * MINUTE_MS

/** One finding at 14:[minute]. The verdict finding helper adds the base time to the elapsed time. */
internal fun finding(
    key: String,
    signalClass: SignalClass,
    minute: Int,
    sim: SimSlot = SIM_0,
    gates: List<GateResult> = emptyList(),
    type: IncidentType = IncidentType.ENCRYPTION_OFF,
): Finding = verdictFinding(
    key = key,
    signalClass = signalClass,
    gates = gates,
    atNs = minute * MINUTE_MS * 1_000_000L,
    sim = sim,
    incidentType = type,
)

internal fun nullCipher(minute: Int, sim: SimSlot = SIM_0, gates: List<GateResult> = emptyList()): Finding =
    finding("null_cipher", SignalClass.STRONG, minute, sim, gates)

internal fun idRequest(minute: Int, sim: SimSlot = SIM_0): Finding =
    finding("id_req_imsi_pre_sec", SignalClass.STRONG, minute, sim, type = IncidentType.SIM_ID_REQUESTED)

internal fun redirect(minute: Int, sim: SimSlot = SIM_0): Finding =
    finding("redirect_2g", SignalClass.MEDIUM, minute, sim, type = IncidentType.FORCED_2G)

/** A group snapshot of [findings]. The times come from the findings. */
internal fun group(
    id: Long,
    findings: List<Finding>,
    cluster: String? = CLUSTER_X,
    closed: CloseReason? = null,
): FindingGroup = FindingGroup(
    id = id,
    sim = findings.first().sim,
    clusterKey = cluster,
    findings = findings,
    firstNs = findings.minOf { it.tsElapsedNs },
    lastNs = findings.maxOf { it.tsElapsedNs },
    firstEpochMs = findings.minOf { it.tsEpochMs },
    lastEpochMs = findings.maxOf { it.tsEpochMs },
    lastActivityNs = findings.maxOf { it.tsElapsedNs },
    droppedFindings = 0,
    replacedFindings = 0,
    closeReason = closed,
)

/** Classifies a finding with its own class. */
internal val testClassify: (Finding) -> ClassifiedFinding = { finding ->
    val step = MappingStep(MappingSource.DEFAULT, finding.signalClass, "test:${finding.signalKey}")
    ClassifiedFinding(finding, finding.signalClass, step, null)
}

internal val testSelector: IncidentTypeSelector by lazy {
    val files = requireNotNull(File("src/main/assets/incident-types").listFiles()) { "The card folder is missing." }
        .filter { it.name.endsWith(".yaml") }
        .map { CardFile(it.name, it.readText()) }
    IncidentTypeSelector(IncidentTypeCardLoader.load(files).cards)
}

/** A clock that tests move by hand. */
internal class TestWallClock(var now: Long = at(0)) : WallClock {
    override fun nowMs(): Long = now
}

/** An in-memory incident store with the ordering and ID rules of the interface. */
internal class MemoryIncidentStore : IncidentStore {
    private val rows = MutableStateFlow<Map<Long, Incident>>(emptyMap())
    private var nextId = 1L
    var upserts: Int = 0
        private set

    val all: List<Incident> get() = rows.value.values.sortedBy { it.id.value }

    override suspend fun upsert(incident: Incident): IncidentId {
        upserts++
        val id = if (incident.id.value == 0L) nextId++ else incident.id.value
        rows.value = rows.value + (id to incident.copy(id = IncidentId(id)))
        return IncidentId(id)
    }

    override suspend fun addFindings(id: IncidentId, findings: List<Finding>) {
        val current = rows.value[id.value] ?: return
        val added = findings.filter { it !in current.signals }
        rows.value = rows.value + (id.value to current.copy(signals = current.signals + added))
    }

    override suspend fun get(id: IncidentId): Incident? = rows.value[id.value]

    override fun observeOpen(): Flow<List<Incident>> =
        rows.map { map -> map.values.filter { it.open }.sortedWith(NEWEST) }

    override suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident> =
        rows.value.values.filter { it.startEpochMs in fromMs..toMs }.sortedWith(NEWEST).take(limit)

    override suspend fun markReviewed(id: IncidentId) {
        val current = rows.value[id.value] ?: return
        rows.value = rows.value + (id.value to current.copy(reviewed = true))
    }

    override suspend fun setUserVerdict(id: IncidentId, verdict: UserVerdict) {
        val current = rows.value[id.value] ?: return
        rows.value = rows.value + (id.value to current.copy(userVerdict = verdict))
    }

    private companion object {
        val NEWEST: Comparator<Incident> =
            compareByDescending<Incident> { it.startEpochMs }.thenByDescending { it.id.value }
    }
}

/** The changes that a notification policy would announce: opened or raised, and not Info. */
internal fun List<IncidentEvent>.intents(): List<IncidentEvent> =
    filter { it.update.raisedVerdict && it.update.incident.verdict != Verdict.INFO }
