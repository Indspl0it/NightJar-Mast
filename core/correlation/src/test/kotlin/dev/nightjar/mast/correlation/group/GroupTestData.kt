package dev.nightjar.mast.correlation.group

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType

// Synthetic test data only: test network 001-01, made-up cell IDs, positions near 0, 0.

internal const val SECOND_NS: Long = 1_000_000_000L
internal const val MINUTE_NS: Long = 60 * SECOND_NS
private const val BASE_EPOCH_MS: Long = 1_700_000_000_000L

internal val SIM_0: SimSlot = SimSlot(0)
internal val SIM_1: SimSlot = SimSlot(1)

internal fun minutes(m: Int, s: Int = 0): Long = m * MINUTE_NS + s * SECOND_NS

internal fun lteCell(eci: Long, mnc: String = "01", tac: Int = 1): CellKey =
    CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = mnc, tac_or_lac = tac, cell_id = eci)

internal fun nrCell(nci: Long, mnc: String = "01"): CellKey =
    CellKey(net_type = NetType.NET_TYPE_NR_SA, mcc = "001", mnc = mnc, tac_or_lac = 1, cell_id = nci)

internal fun gsmCell(lac: Int, ci: Long): CellKey =
    CellKey(net_type = NetType.NET_TYPE_GSM, mcc = "001", mnc = "01", tac_or_lac = lac, cell_id = ci)

internal fun umtsCell(lac: Int, cid: Long): CellKey =
    CellKey(net_type = NetType.NET_TYPE_UMTS, mcc = "001", mnc = "01", tac_or_lac = lac, cell_id = cid)

internal fun localCell(arfcn: Int, pci: Int): CellKey =
    CellKey(net_type = NetType.NET_TYPE_LTE, arfcn = arfcn, pci = pci)

/** The canonical key of a synthetic 5G cell in network 001-01. */
internal fun nrKey(nci: Long, mnc: String = "01"): String = "nr:001-$mnc:1:$nci"

/** A fix [northM] metres north of 0, 0 with 10 m accuracy. */
internal fun fixNorth(northM: Double, accuracyM: Double? = 10.0): PositionFix =
    PositionFix(latitudeDeg = northM / METRES_PER_DEGREE, longitudeDeg = 0.0, accuracyM = accuracyM)

private const val METRES_PER_DEGREE: Double = 111_195.0

internal fun finding(
    signalKey: String = "null_cipher",
    atNs: Long = 0L,
    sim: SimSlot = SIM_0,
    cell: CellKey? = lteCell(256),
    signalClass: SignalClass = SignalClass.STRONG,
    clusterKey: String = "from_analyzer",
    evidenceSeq: Long = 1L,
): Finding = Finding(
    analyzerId = "test_analyzer",
    analyzerVersion = 1,
    sim = sim,
    rawSeverity = RawSeverity.HIGH,
    signalClass = signalClass,
    incidentType = IncidentType.ENCRYPTION_OFF,
    reason = "test_reason",
    signalKey = signalKey,
    phenomenon = signalKey,
    tags = emptyList(),
    clusterKey = clusterKey,
    evidenceSeqs = listOf(evidenceSeq),
    gatesEvaluated = emptyList(),
    rateBased = false,
    confidence = Confidence.CONFIDENCE_HIGH,
    cellKey = cell,
    tsElapsedNs = atNs,
    tsEpochMs = (BASE_EPOCH_MS + atNs / 1_000_000L).coerceAtLeast(0L),
)

/** A clock that tests set by hand. */
internal class TestClock(var nowNs: Long = 0L) : ElapsedClock {
    override fun elapsedNanos(): Long = nowNs
}

/** A fix source backed by a map of canonical cell key to fixes. */
internal class MapFixSource(private val fixes: Map<String, List<PositionFix>> = emptyMap()) : ServingFixSource {
    var calls: Int = 0
        private set

    override fun fixesWhileServing(cellKey: String): List<PositionFix> {
        calls++
        return fixes[cellKey].orEmpty()
    }
}

/**
 * A grouper driven the way replay drives it: before each finding the clock moves forward to the
 * finding time. The clock never moves back, so a test can still set a later time by hand.
 */
internal class ReplayGrouper(val clock: TestClock, val grouper: IncidentGrouper) {
    fun accept(finding: Finding): GroupingUpdate {
        if (finding.tsElapsedNs > clock.nowNs) clock.nowNs = finding.tsElapsedNs
        return grouper.accept(finding)
    }

    fun closeIdle(): List<FindingGroup> = grouper.closeIdle()

    fun nextCloseInMs(): Long? = grouper.nextCloseInMs()

    fun openGroups(): List<FindingGroup> = grouper.openGroups()

    fun stats(): GroupingStats = grouper.stats()
}

internal fun grouper(
    clock: TestClock = TestClock(),
    config: GroupingConfig = GroupingConfig(),
    fixes: ServingFixSource = MapFixSource(),
): ReplayGrouper = ReplayGrouper(clock, rawGrouper(clock, config, fixes))

/** A grouper whose clock moves only when the test sets it. */
internal fun rawGrouper(
    clock: ElapsedClock = TestClock(),
    config: GroupingConfig = GroupingConfig(),
    fixes: ServingFixSource = MapFixSource(),
): IncidentGrouper = IncidentGrouper(TowerClusterer(fixes), clock, config)
