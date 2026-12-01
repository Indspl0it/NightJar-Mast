package dev.nightjar.mast.recorder.replay.runner

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.detection.defaultSignalClass
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.events.RecordedEvent
import dev.nightjar.mast.recorder.replay.source.EventPosition
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.RecordedEventReader
import dev.nightjar.mast.recorder.replay.source.RecordedGap
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import nightjar.contract.v1.Confidence

// Synthetic values only: no real cell, subscriber or place.

/** 2026-01-01T00:00:00Z. */
internal const val T0: Long = 1_767_225_600_000L

internal const val HOUR_MS: Long = 3_600_000L

internal fun finding(
    signalKey: String = "null_cipher",
    sim: Int = 0,
    tsEpochMs: Long = T0,
    analyzerId: String = "null_cipher",
    analyzerVersion: Int = 1,
): Finding = Finding(
    analyzerId = analyzerId,
    analyzerVersion = analyzerVersion,
    sim = SimSlot(sim),
    rawSeverity = RawSeverity.HIGH,
    signalClass = defaultSignalClass(RawSeverity.HIGH),
    incidentType = IncidentType.ENCRYPTION_OFF,
    reason = "reason_$signalKey",
    signalKey = signalKey,
    phenomenon = "ciphering_off",
    tags = emptyList(),
    clusterKey = Finding.NO_CLUSTER,
    evidenceSeqs = listOf(1L),
    gatesEvaluated = emptyList(),
    rateBased = false,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    cellKey = null,
    tsElapsedNs = 1_000L,
    tsEpochMs = tsEpochMs,
)

internal fun incident(id: Long, verdict: Verdict, signals: List<Finding>): Incident = Incident(
    id = IncidentId(id),
    type = IncidentType.ENCRYPTION_OFF,
    verdict = verdict,
    verdictBeforeGates = verdict,
    sims = signals.map { it.sim }.toSet().ifEmpty { setOf(SimSlot(0)) },
    cells = emptyList(),
    startNs = 1_000L,
    endNs = 2_000L,
    startEpochMs = T0,
    endEpochMs = T0 + 60_000L,
    open = false,
    foldCount = 1,
    signals = signals,
    gatesApplied = emptySet(),
    actionsTaken = emptyList(),
    userVerdict = UserVerdict.NONE,
    reviewed = false,
)

/** A reader that knows only boots. The runner reads boots to cut segments; the pipeline reads events. */
internal class BootReader(private val boots: List<RecordedBoot>) : RecordedEventReader {
    var bootCalls = 0
        private set

    override suspend fun boots(fromMs: Long, toMs: Long, sims: Set<Int>): List<RecordedBoot> {
        bootCalls++
        return boots.filter { it.firstMs < toMs }
    }

    override suspend fun events(
        bootId: String,
        fromMs: Long,
        toMs: Long,
        sims: Set<Int>,
        after: EventPosition?,
        limit: Int,
    ): List<RecordedEvent> = emptyList()

    override suspend fun gaps(fromMs: Long, toMs: Long): List<RecordedGap> = emptyList()
}

/**
 * An in-memory `replay_runs` table with the replay findings. Each write is atomic, like a store
 * transaction. [beforeWrite] runs before each conditional write, to put a race between the read and
 * the write.
 */
internal class FakeRunStore : ReplayRunStore {
    private val rows = LinkedHashMap<Long, ReplayRunRecord>()
    private var nextId = 1L

    /** The replay findings per run ID. */
    val findings = LinkedHashMap<Long, MutableList<Finding>>()

    /** Every conditional write, in order: the state written. */
    val writes = ArrayList<ReplayRunState>()

    var beforeWrite: suspend () -> Unit = {}
    var failCommit: Exception? = null

    override suspend fun insert(record: ReplayRunRecord): Long {
        val id = nextId++
        rows[id] = record.copy(id = id)
        return id
    }

    override suspend fun get(id: Long): ReplayRunRecord? = rows[id]

    override suspend fun replaceIf(record: ReplayRunRecord, expected: Set<ReplayRunState>): ReplayWrite {
        beforeWrite()
        val old = rows[record.id] ?: return ReplayWrite.Missing
        if (old.state !in expected) return ReplayWrite.Conflict(old.state)
        rows[record.id] = record
        writes += record.state
        return ReplayWrite.Done
    }

    override suspend fun commitSegment(
        record: ReplayRunRecord,
        findings: List<Finding>,
        expected: Set<ReplayRunState>,
    ): ReplayWrite {
        beforeWrite()
        failCommit?.let { throw it }
        val old = rows[record.id] ?: return ReplayWrite.Missing
        if (old.state !in expected) return ReplayWrite.Conflict(old.state)
        this.findings.getOrPut(record.id) { ArrayList() } += findings
        rows[record.id] = record
        writes += record.state
        return ReplayWrite.Done
    }

    override suspend fun unfinished(): List<ReplayRunRecord> =
        rows.values.filter { !it.state.finished }.sortedBy { it.createdMs }

    fun delete(id: Long) {
        rows.remove(id)
    }

    fun put(record: ReplayRunRecord) {
        rows[record.id] = record
    }
}

/**
 * A pipeline that makes one finding per hour of each segment, at the start of each whole hour, with
 * one incident per finding. Every second finding is on SIM 1. The result depends only on the range,
 * like the real isolated pipeline. [hook] runs before each segment.
 */
internal class HourlyPipeline : ReplayPipeline {
    val calls = ArrayList<ReplayRange>()
    var hook: suspend (ReplayRange) -> Unit = {}

    override suspend fun replay(range: ReplayRange, analyzers: List<ReplayAnalyzer>): ReplaySegmentResult {
        calls += range
        hook(range)
        val first = (range.fromMs + HOUR_MS - 1) / HOUR_MS * HOUR_MS
        val findings = generateSequence(first) { it + HOUR_MS }
            .takeWhile { it < range.toMs }
            .map { ts -> finding(sim = ((ts / HOUR_MS) % 2).toInt(), tsEpochMs = ts) }
            .toList()
        val incidents = findings.mapIndexed { i, f ->
            incident(f.tsEpochMs, if (i % 5 == 4) Verdict.WORTH_A_LOOK else Verdict.INFO, listOf(f))
        }
        return ReplaySegmentResult(
            findings = findings,
            incidents = incidents,
            analyzers = listOf(ReplayAnalyzerRun("null_cipher", 1, "installed", findings.size.toLong())),
            eventsRead = findings.size * 10L,
            eventsReplayed = findings.size * 9L,
            eventsUndecodable = findings.size.toLong(),
        )
    }
}
