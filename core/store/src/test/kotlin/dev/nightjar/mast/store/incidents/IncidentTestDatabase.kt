package dev.nightjar.mast.store.incidents

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import dev.nightjar.mast.store.activity.ReplayRunEntity
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.IncidentState
import dev.nightjar.mast.store.api.Verdict
import dev.nightjar.mast.store.control.JournalEntity
import dev.nightjar.mast.store.events.SimEntity
import org.robolectric.RuntimeEnvironment

/**
 * An in-memory database with the incident group and the three parent tables it points at.
 *
 * The parent tables (`sims`, `journal`, `replay_runs`) belong to other groups. Tests fill them with plain
 * SQL through [exec], so they depend only on the frozen column names and not on the parent entity classes.
 */
@Database(
    entities = [
        SimEntity::class,
        JournalEntity::class,
        ReplayRunEntity::class,
        IncidentEntity::class,
        IncidentSimEntity::class,
        IncidentCellEntity::class,
        IncidentGateEntity::class,
        IncidentActionEntity::class,
        FindingEntity::class,
        FindingEvidenceEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class IncidentTestDatabase : RoomDatabase() {
    abstract fun incidentDao(): RoomIncidentDao

    abstract fun findingDao(): RoomFindingDao

    abstract fun timelineDao(): IncidentTimelineDao

    /** Runs one SQL statement on the open database. */
    fun exec(sql: String, vararg args: Any?) {
        openHelper.writableDatabase.execSQL(sql, args)
    }

    /** Returns the value of the named column of every row of the query as text. */
    fun column(sql: String, name: String): List<String?> = rows(sql, name).map { it.single() }

    /** Returns the values of the named columns of every row of the query as text, in the order of [names]. */
    fun rows(sql: String, vararg names: String): List<List<String?>> {
        val result = mutableListOf<List<String?>>()
        openHelper.readableDatabase.query(sql).use { cursor ->
            val indexes = names.map { cursor.getColumnIndexOrThrow(it) }
            while (cursor.moveToNext()) result += indexes.map { cursor.getString(it) }
        }
        return result
    }

    /** Adds a `sims` row with a synthetic hash. */
    fun addSim(id: Long) = exec(
        "INSERT INTO sims (id, iccid_hash, chip_color, first_seen_ms, last_seen_ms, active) VALUES (?, ?, ?, 0, 0, 1)",
        id,
        "test-sim-hash-$id",
        "sim_a",
    )

    /** Adds a committed `journal` row. */
    fun addJournalTxn(txnId: String) = exec(
        "INSERT INTO journal (txn_id, feature_id, action_id, mechanism, target, state, trigger, begun_ms) " +
            "VALUES (?, 'block_2g', 'apply', 'framework', 'test-target', 'committed', 'preset', 0)",
        txnId,
    )

    /** Adds a complete `replay_runs` row. */
    fun addReplayRun(id: Long) = exec(
        "INSERT INTO replay_runs (id, created_ms, source, analyzers, state) VALUES (?, 0, 'corpus', '[]', 'complete')",
        id,
    )

    companion object {
        /** A fresh database for one test. Room turns on foreign keys for a schema that declares them. */
        fun create(): IncidentTestDatabase {
            val context: Context = RuntimeEnvironment.getApplication()
            return Room.inMemoryDatabaseBuilder(context, IncidentTestDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        }
    }
}

/** An open incident with synthetic values. */
internal fun incident(
    signature: String = "sig-forced-2g",
    openedMs: Long = 1_000,
    lastMs: Long = 2_000,
    state: String = IncidentState.OPEN,
    kind: String = "forced_2g",
) = IncidentRow(
    kind = kind,
    verdict = Verdict.WORTH_A_LOOK,
    verdictMax = Verdict.LIKELY_ATTACK,
    verdictPreGate = Verdict.LIKELY_ATTACK,
    state = state,
    signatureHash = signature,
    primaryCellKey = "lte:001-01:1:1",
    openedMs = openedMs,
    lastMs = lastMs,
    ruleVersion = "1",
)

/** A live finding with synthetic values. */
internal fun finding(
    incidentId: Long? = null,
    signalId: String = "downgrade_2g",
    tsMs: Long = 1_500,
    replayRunId: Long? = null,
    simId: Long? = null,
) = FindingRow(
    incidentId = incidentId,
    analyzerId = "network_downgrade",
    analyzerVersion = 1,
    analyzerOrigin = "bundled",
    signalId = signalId,
    severity = "high",
    strength = "strong",
    reasonKey = "reason_forced_2g",
    simId = simId,
    cellKey = "gsm:001-01:1:1",
    tsMs = tsMs,
    gatesEvaluated = "[]",
    replayRunId = replayRunId,
)
