package dev.nightjar.mast.store.export.collect

import dev.nightjar.mast.store.api.fake.FakeStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

/**
 * The collector output for the golden store equals the golden file below, line for line. Each line is
 * the record type, its time and its canonical data.
 */
class RecordCollectorGoldenTest {

    @Test
    fun goldenStoreGivesGoldenRecords() = runTest {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10, 11), includeDownloadLog = true), requestedMs = 1_300_000)
            .toList()

        assertEquals(GOLDEN.lines(), records.map(CollectorFixture::line))
    }

    @Test
    fun goldenRecordsHoldNoSimHash() = runTest {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)

        val text = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10), includeDownloadLog = true), requestedMs = 1_300_000)
            .toList()
            .joinToString("\n", transform = CollectorFixture::line)

        assertFalse("hash-a" in text)
        assertFalse("hash-b" in text)
        assertFalse("sig-10" in text)
    }

    @Test
    fun secondCollectionGivesTheSameRecords() = runTest {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)
        val collector = CollectorFixture.collector(store)
        val selection = ExportSelection.Incidents(setOf(10, 11), includeDownloadLog = true)

        val first = collector.collect(selection, requestedMs = 1_300_000).toList()
        val second = collector.collect(selection, requestedMs = 1_300_000).toList()

        assertEquals(first, second)
    }

    private companion object {
        val GOLDEN = """
        gap 950000 {"cause":"bridge_down","count":null,"end_ms":960000,"id":50,"origin":"monitoring","ref_id":null,"scope":null,"sim_id":null,"start_ms":950000}
        incident 1000000 {"actions":[{"feature_id":"block_2g","id":30,"initiated_by":"policy","journal_txn":"77","outcome":"applied","ts_ms":1020000}],"cells":[{"cell_key":"cell-a","role":"serving"}],"closed_ms":1120000,"fold_count":1,"gates":[{"detail":null,"fired_ms":1010000,"gate_id":"attach_window","place_key":null},{"detail":null,"fired_ms":1015000,"gate_id":"two_g_normal_here","place_key":"pk-77"}],"id":10,"kind":"forced_2g","last_ms":1060000,"opened_ms":1000000,"primary_cell_key":"cell-a","reviewed_ms":null,"rule_version":"1","sim_ids":[1],"state":"closed","user_verdict":null,"user_verdict_ms":null,"verdict":2,"verdict_max":2,"verdict_pre_gate":2}
        event 1004000 {"backend":"qualcomm","boot_id":"b1","cell_key":"cell-a","confidence":2,"id":100,"payload_hex":"0102","qdb_ref":null,"raw_refs_hex":null,"schema_version":1,"seq":1,"sim_id":1,"source":1,"ts_elapsed_ns":"5000000000","ts_ms":1004000,"type":7}
        event 1004500 {"backend":"qualcomm","boot_id":"b1","cell_key":"cell-a","confidence":2,"id":101,"payload_hex":"ff","qdb_ref":"q1","raw_refs_hex":"05","schema_version":1,"seq":2,"sim_id":1,"source":1,"ts_elapsed_ns":"5500000000","ts_ms":1004500,"type":7}
        finding 1005000 {"analyzer_id":"network_downgrade","analyzer_origin":"bundled","analyzer_version":3,"cell_key":"cell-a","evidence_event_ids":[100,101,999],"gates_evaluated":[{"fired":true,"gate":"attach_window"}],"id":20,"incident_id":10,"reason_key":"forced_2g","replay_run_id":null,"signal_id":"downgrade_2g","sim_id":1,"strength":"strong","ts_ms":1005000}
        gap 1005000 {"cause":"evidence_unavailable","count":1,"end_ms":null,"id":null,"origin":"export","ref_id":20,"scope":"evidence","sim_id":null,"start_ms":1005000}
        journal 1020000 {"abort_reason":null,"action_id":"set_pref","begun_ms":1020000,"committed_ms":1020500,"feature_id":"block_2g","mechanism":"framework","new_value_hex":"09","prev_absent":false,"prev_value_hex":"0b","readback_hex":"09","revert_of_txn":null,"reverted_ms":null,"risky":false,"sim_id":1,"state":"committed","target":"preferred_network","trigger":"preset","txn_id":"77","watchdog_until_ms":null}
        event 1050000 {"backend":"qualcomm","boot_id":"b1","cell_key":"cell-b","confidence":2,"id":102,"payload_hex":"03","qdb_ref":null,"raw_refs_hex":null,"schema_version":1,"seq":3,"sim_id":2,"source":1,"ts_elapsed_ns":"6000000000","ts_ms":1050000,"type":7}
        restart 1070000 {"cell_key":"cell-a","crash_marker_ref":null,"event_id":null,"id":60,"reason":"ssr","ssr_count":1,"ts_ms":1070000}
        download 1080000 {"blocked_reason":null,"bytes_in":2048,"bytes_out":0,"duration_ms":120,"host":"tiles.example.org","id":70,"job_id":"j1","method":"GET","path":"/tiles/{z}/{x}/{y}.pbf","purpose":"tiles","region_box":{"e_e7":780000000,"n_e7":130000000,"s_e7":120000000,"w_e7":770000000},"region_box_state":"ok","status":200,"tile_x":2876,"tile_y":1820,"tile_z":12,"ts_ms":1080000}
        event 1100000 {"backend":"qualcomm","boot_id":"b1","cell_key":"cell-a","confidence":2,"id":104,"payload_hex":"04","qdb_ref":null,"raw_refs_hex":null,"schema_version":1,"seq":5,"sim_id":1,"source":1,"ts_elapsed_ns":"9100000000000000","ts_ms":1100000,"type":7}
        gap 1150000 {"cause":"app_killed","count":null,"end_ms":null,"id":51,"origin":"monitoring","ref_id":null,"scope":null,"sim_id":null,"start_ms":1150000}
        gap 1300000 {"cause":"incident_unavailable","count":1,"end_ms":null,"id":null,"origin":"export","ref_id":11,"scope":"incidents","sim_id":null,"start_ms":1300000}
        event 2000000 {"backend":"qualcomm","boot_id":"b1","cell_key":"cell-a","confidence":2,"id":105,"payload_hex":"05","qdb_ref":null,"raw_refs_hex":null,"schema_version":1,"seq":6,"sim_id":1,"source":1,"ts_elapsed_ns":"7000000000","ts_ms":2000000,"type":7}
        journal 5000000 {"abort_reason":null,"action_id":"set_pref","begun_ms":5000000,"committed_ms":5000100,"feature_id":"block_2g","mechanism":"framework","new_value_hex":"0b","prev_absent":false,"prev_value_hex":"09","readback_hex":null,"revert_of_txn":"77","reverted_ms":null,"risky":false,"sim_id":1,"state":"committed","target":"preferred_network","trigger":"restore_all","txn_id":"78","watchdog_until_ms":null}
        """.trimIndent()
    }
}
