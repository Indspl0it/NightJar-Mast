package dev.nightjar.mast.store.incidents

import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/**
 * The incident group tables match the schema text: columns in order, named indexes,
 * foreign keys with their delete actions, and column defaults.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IncidentSchemaTest {
    private lateinit var db: IncidentTestDatabase

    @Before
    fun setUp() {
        db = IncidentTestDatabase.create()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun columnsMatchTheSchemaInOrder() {
        val expected = mapOf(
            "incidents" to listOf(
                "id", "kind", "verdict", "verdict_max", "verdict_pre_gate", "state", "signature_hash",
                "primary_cell_key", "opened_ms", "last_ms", "closed_ms", "fold_count", "user_verdict",
                "user_verdict_ms", "reviewed_ms", "rule_version",
            ),
            "incident_sims" to listOf("incident_id", "sim_id"),
            "incident_cells" to listOf("incident_id", "cell_key", "role"),
            "incident_gates" to listOf("incident_id", "gate_id", "fired_ms", "detail"),
            "incident_actions" to listOf(
                "id", "incident_id", "feature_id", "journal_txn", "initiated_by", "outcome", "ts_ms",
            ),
            "findings" to listOf(
                "id", "incident_id", "analyzer_id", "analyzer_version", "analyzer_origin", "signal_id", "severity",
                "strength", "reason_key", "sim_id", "cell_key", "ts_ms", "gates_evaluated", "replay_run_id",
            ),
            "finding_evidence" to listOf("finding_id", "event_id", "seq"),
        )

        expected.forEach { (table, columns) ->
            assertEquals(columns, db.column("PRAGMA table_info(`$table`)", "name"), table)
        }
    }

    @Test
    fun namedIndexesMatchTheSchema() {
        val expected = mapOf(
            "incidents" to setOf("idx_incidents_state_verdict", "idx_incidents_opened", "idx_incidents_signature"),
            "incident_sims" to setOf("idx_incident_sims_sim"),
            "incident_cells" to setOf("idx_incident_cells_cell"),
            "incident_gates" to emptySet(),
            "incident_actions" to setOf("idx_incident_actions_incident"),
            "findings" to setOf("idx_findings_incident", "idx_findings_signal_ts", "idx_findings_replay"),
            "finding_evidence" to setOf("idx_finding_evidence_event"),
        )

        expected.forEach { (table, indexes) ->
            // Automatic indexes for primary keys start with "sqlite_autoindex" and are not part of the schema text.
            val named = db.column("PRAGMA index_list(`$table`)", "name")
                .filterNotNull()
                .filterNot { it.startsWith("sqlite_autoindex") }
                .toSet()
            assertEquals(indexes, named, table)
        }
        assertEquals(
            listOf("signature_hash", "last_ms"),
            db.column("PRAGMA index_info(`idx_incidents_signature`)", "name"),
        )
        assertEquals(listOf("signal_id", "ts_ms"), db.column("PRAGMA index_info(`idx_findings_signal_ts`)", "name"))
    }

    @Test
    fun foreignKeysMatchTheSchema() {
        // Each entry: child column -> parent table, parent column, delete action.
        val expected = mapOf(
            "incident_sims" to setOf(
                listOf("incident_id", "incidents", "id", "CASCADE"),
                listOf("sim_id", "sims", "id", "NO ACTION"),
            ),
            "incident_cells" to setOf(listOf("incident_id", "incidents", "id", "CASCADE")),
            "incident_gates" to setOf(listOf("incident_id", "incidents", "id", "CASCADE")),
            "incident_actions" to setOf(
                listOf("incident_id", "incidents", "id", "CASCADE"),
                listOf("journal_txn", "journal", "txn_id", "NO ACTION"),
            ),
            "findings" to setOf(
                listOf("incident_id", "incidents", "id", "CASCADE"),
                listOf("sim_id", "sims", "id", "NO ACTION"),
                listOf("replay_run_id", "replay_runs", "id", "CASCADE"),
            ),
            "finding_evidence" to setOf(listOf("finding_id", "findings", "id", "CASCADE")),
            "incidents" to emptySet(),
        )

        expected.forEach { (table, keys) ->
            val actual = db.rows("PRAGMA foreign_key_list(`$table`)", "from", "table", "to", "on_delete").toSet()
            assertEquals(keys, actual, table)
        }
    }

    @Test
    fun columnDefaultsMatchTheSchema() = runTest {
        db.exec(
            "INSERT INTO incidents (kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, " +
                "opened_ms, last_ms, rule_version) VALUES ('info', 0, 0, 0, 'open', 'sig', 1, 1, '1')",
        )
        db.exec(
            "INSERT INTO findings (analyzer_id, analyzer_version, analyzer_origin, signal_id, severity, strength, " +
                "reason_key, ts_ms, gates_evaluated) VALUES ('a', 1, 'bundled', 's', 'low', 'weak', 'r', 1, '[]')",
        )

        val incident = db.incidentDao().incidentsBetween(0, 10).single()
        assertEquals(1, incident.foldCount)
        assertEquals(1, db.findingDao().findingsBySignal("s", 0, 10).size)
    }
}
