package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.flow.Flow
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.CellKey
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.db.NightJarDatabase
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType

/** A clock that stands still unless a test moves it. */
class FixedRepoClock(var elapsed: Long = ELAPSED_NS, var wall: Long = WALL_MS) : StoreRepoClock {
    override fun elapsedNs(): Long = elapsed

    override fun wallMs(): Long = wall

    companion object {
        const val ELAPSED_NS: Long = 1_000_000_000_000L
        const val WALL_MS: Long = 1_700_000_000_000L
    }
}

/** A journal store that answers [get] from [records] and supports nothing else. */
class MapJournalStore : JournalStore {
    val records = HashMap<TxnId, JournalRecord>()

    override suspend fun get(txn: TxnId): JournalRecord? = records[txn]

    override suspend fun begin(record: JournalRecord): Boolean = error("not used")

    override suspend fun transition(
        txn: TxnId,
        state: JournalState,
        atMs: Long,
        readback: String?,
        abortReason: String?,
    ): Boolean = error("not used")

    override suspend fun unresolved(): List<JournalRecord> = error("not used")

    override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> = error("not used")

    override fun observe(limit: Int): Flow<List<JournalRecord>> = error("not used")
}

/** A committed journal record of [txn], started by [trigger]. */
fun journalRecord(
    txn: TxnId,
    state: JournalState = JournalState.COMMITTED,
    trigger: String = "preset",
    abortReason: String? = null,
) = JournalRecord(
    txnId = txn,
    featureId = "block_2g",
    actionId = "apply",
    mechanism = "framework",
    target = "test-target",
    state = state,
    trigger = trigger,
    abortReason = abortReason,
    begunMs = 500L,
    committedMs = if (state == JournalState.COMMITTED) 600L else null,
    revertedMs = if (state == JournalState.REVERTED) 700L else null,
)

/** The elapsed time that the repositories compute for [epochMs] with the default [FixedRepoClock]. */
fun elapsedAt(epochMs: Long): Long = FixedRepoClock.ELAPSED_NS - (FixedRepoClock.WALL_MS - epochMs) * 1_000_000L

/** A synthetic serving cell key, test network 001-01. */
fun cell(cid: Long) = requireNotNull(CellKey.toProto(CellKey.global("lte", "001", "01", 1, cid)))

/** Adds a SIM row that holds [slot], first seen at [firstSeenMs]. Returns its id. */
suspend fun NightJarDatabase.addSim(slot: Int, hash: String = "test-sim-hash-$slot", firstSeenMs: Long = 0L): Long =
    eventDao().upsertSim(
        SimRow(
            iccidHash = hash,
            slot = slot,
            chipColor = if (slot == 0) "sim_a" else "sim_b",
            firstSeenMs = firstSeenMs,
            lastSeenMs = firstSeenMs,
        ),
    )

/** Adds an `events` row with the sequence number [seq] at [tsMs], with no body. Returns its row ID. */
suspend fun NightJarDatabase.addEvent(
    seq: Long,
    tsMs: Long,
    source: Int = 1,
    bootId: String = "test-boot",
    simId: Long? = null,
    backend: String = "test",
): Long = eventDao().insertEvents(
    listOf(
        EventRow(
            bootId = bootId,
            source = source,
            seq = seq,
            tsElapsedNs = 0L,
            tsMs = tsMs,
            simId = simId,
            confidence = 1,
            backend = backend,
            type = 0,
            schemaVersion = 0,
            payload = Blob.EMPTY,
        ),
    ),
).single()

/** Adds a committed journal row with the transaction ID [txnText]. */
fun NightJarDatabase.addJournalTxn(txnText: String) {
    openHelper.writableDatabase.execSQL(
        "INSERT INTO journal (txn_id, feature_id, action_id, mechanism, target, state, trigger, begun_ms) " +
            "VALUES (?, 'block_2g', 'apply', 'framework', 'test-target', 'committed', 'preset', 0)",
        arrayOf<Any?>(txnText),
    )
}

/** A finding that the store can hold exactly. */
fun finding(
    tsEpochMs: Long = FixedRepoClock.WALL_MS - 30_000L,
    sim: SimSlot = SimSlot(0),
    signalKey: String = "forced_2g_redirect",
    evidenceSeqs: List<Long> = listOf(11L, 12L),
    clusterKey: String = "cluster-a",
    sourceEventSeq: Long? = null,
    sourceEventSource: Int? = null,
    sourceEventBackend: String? = null,
) = Finding(
    analyzerId = "network_downgrade",
    analyzerVersion = 3,
    sim = sim,
    rawSeverity = RawSeverity.HIGH,
    signalClass = SignalClass.STRONG,
    incidentType = IncidentType.FORCED_2G,
    reason = "reason_forced_2g",
    signalKey = signalKey,
    phenomenon = "redirect_to_2g",
    tags = listOf("downgrade", "redirect"),
    clusterKey = clusterKey,
    evidenceSeqs = evidenceSeqs,
    gatesEvaluated = listOf(
        GateResult(
            GateId.ATTACH_WINDOW,
            fired = false,
            explanationKey = "gate_attach_window",
            evidence = mapOf("age_s" to "40"),
        ),
        GateResult(GateId.COVERAGE_HOLE, fired = true, explanationKey = "gate_coverage_hole", evidence = emptyMap()),
    ),
    rateBased = false,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    cellKey = cell(100),
    tsElapsedNs = elapsedAt(tsEpochMs),
    tsEpochMs = tsEpochMs,
    formatArgs = listOf(
        FindingFormatArg.Count(3),
        FindingFormatArg.Duration(40_000),
        FindingFormatArg.NetworkType(NetType.NET_TYPE_GSM),
        FindingFormatArg.Masked("***0001"),
    ),
    sourceEventSeq = sourceEventSeq,
    sourceEventSource = sourceEventSource,
    sourceEventBackend = sourceEventBackend,
)

/** An incident that the store can hold exactly, with the default [FixedRepoClock]. */
fun incident(
    id: Long = 0L,
    startEpochMs: Long = FixedRepoClock.WALL_MS - 60_000L,
    endEpochMs: Long = FixedRepoClock.WALL_MS - 10_000L,
    sims: Set<SimSlot> = setOf(SimSlot(0)),
    open: Boolean = true,
    signals: List<Finding> = listOf(finding()),
    verdict: Verdict = Verdict.WORTH_A_LOOK,
) = Incident(
    id = IncidentId(id),
    type = IncidentType.FORCED_2G,
    verdict = verdict,
    verdictBeforeGates = Verdict.LIKELY_ATTACK,
    sims = sims,
    cells = listOf(cell(100), cell(7), cell(50)),
    startNs = elapsedAt(startEpochMs),
    endNs = elapsedAt(endEpochMs),
    startEpochMs = startEpochMs,
    endEpochMs = endEpochMs,
    open = open,
    foldCount = signals.size.coerceAtLeast(1),
    signals = signals,
    gatesApplied = setOf(GateId.COVERAGE_HOLE),
    actionsTaken = emptyList(),
    userVerdict = UserVerdict.NONE,
    reviewed = false,
)

/** [incident] as the store gives it back: the cells with the primary cell first, then in key order. */
fun Incident.asStored(): Incident {
    val primary = cells.firstOrNull() ?: return this
    val rest = cells.drop(1).distinct().filter { it != primary }
        .sortedBy { requireNotNull(CellKey.of(it)) }
    return copy(cells = listOf(primary) + rest)
}
