package dev.nightjar.mast.app.wiring.sim

import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.SimRow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.Source
import okio.ByteString.Companion.toByteString
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SimRegistryTest {

    /** In-memory SIM rows with the slot rule of the store DAO. */
    private class FakeStore : SimRowStore {
        val rows = mutableListOf<SimRow>()
        private var nextId = 1L

        override suspend fun upsert(row: SimRow): Long {
            val index = rows.indexOfFirst { it.iccidHash == row.iccidHash }
            if (index >= 0) {
                val id = rows[index].id
                rows[index] = row.copy(id = id)
                return id
            }
            val id = nextId++
            rows += row.copy(id = id)
            return id
        }

        override suspend fun rekey(id: Long, newHash: String): Boolean {
            val index = rows.indexOfFirst { it.id == id }
            if (index < 0 || rows.any { it.iccidHash == newHash }) return false
            rows[index] = rows[index].copy(iccidHash = newHash)
            return true
        }

        override suspend fun all(): List<SimRow> = rows.toList()

        override suspend fun simIdForSlot(slot: SimSlot, atMs: Long): Long? = rows
            .filter { it.slot == slot.index && it.firstSeenMs <= atMs }
            .maxWithOrNull(compareBy<SimRow>({ it.firstSeenMs }, { it.id }))
            ?.id
    }

    private val store = FakeStore()
    private val warnings = mutableListOf<String>()
    private val registry = SimRegistry(store) { message, _ -> warnings += message }

    private fun hash(fill: Int): IdHash = IdHash(value_ = ByteArray(16) { fill.toByte() }.toByteString())

    private fun event(
        change: SimChanged.Change,
        slot: Int,
        atMs: Long,
        iccid: IdHash? = hash(1),
    ) = NormalizedEvent(
        seq = atMs,
        ts_elapsed_ns = atMs * 1_000_000,
        sim = slot,
        source = Source.SOURCE_UNSPECIFIED,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "aosp",
        ts_wall_ms = atMs,
        schema_minor = 1,
        sim_changed = SimChanged(change = change, iccid_hash = iccid),
    )

    @Test
    fun a_new_sim_gets_one_row_with_the_hash_only() = runTest {
        assertEquals(SimUpdate.INSERTED, registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 0, 1_000)))

        val row = store.rows.single()
        assertEquals("01".repeat(16), row.iccidHash)
        assertNull(row.iccidTail)
        assertEquals(0, row.slot)
        assertEquals(SimRegistry.CHIP_SLOT_1, row.chipColor)
        assertEquals(1_000L, row.firstSeenMs)
        assertTrue(row.active)
    }

    @Test
    fun a_reinserted_sim_keeps_its_row_colour_and_first_seen_time() = runTest {
        registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 0, 1_000))
        registry.onEvent(event(SimChanged.Change.CHANGE_REMOVED, 0, 2_000))
        assertNull(store.rows.single().slot)

        assertEquals(SimUpdate.UPDATED, registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 1, 3_000)))

        val row = store.rows.single()
        assertEquals(1L, row.id)
        assertEquals(1, row.slot)
        assertEquals(SimRegistry.CHIP_SLOT_1, row.chipColor)
        assertEquals(1_000L, row.firstSeenMs)
        assertEquals(3_000L, row.lastSeenMs)
        assertTrue(row.active)
    }

    @Test
    fun samples_find_the_sim_id_only_after_the_row_exists() = runTest {
        assertNull(registry.simIdForSlot(SimSlot(0), 500))
        registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 0, 1_000))

        assertEquals(1L, registry.simIdForSlot(SimSlot(0), 1_500))
        assertNull(registry.simIdForSlot(SimSlot(1), 1_500))
        assertNull(registry.simIdForSlot(SimSlot.DEVICE, 1_500))
    }

    @Test
    fun a_new_sim_in_a_slot_takes_it_from_the_old_sim() = runTest {
        registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 0, 1_000, hash(1)))
        registry.onEvent(event(SimChanged.Change.CHANGE_ICCID_CHANGED, 0, 2_000, hash(2)))

        val old = store.rows.first { it.iccidHash == "01".repeat(16) }
        val new = store.rows.first { it.iccidHash == "02".repeat(16) }
        assertNull(old.slot)
        assertEquals(false, old.active)
        assertEquals(new.id, registry.simIdForSlot(SimSlot(0), 2_500))

        // The old SIM comes back: it takes the slot again, and the lookup finds it.
        registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 0, 3_000, hash(1)))
        assertNull(store.rows.first { it.id == new.id }.slot)
        assertEquals(old.id, store.rows.single { it.slot == 0 }.id)
    }

    @Test
    fun two_slots_get_two_rows_and_two_colours() = runTest {
        registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 0, 1_000, hash(1)))
        registry.onEvent(event(SimChanged.Change.CHANGE_ESIM_PROFILE_ENABLED, 1, 1_000, hash(2)))

        assertEquals(listOf(SimRegistry.CHIP_SLOT_1, SimRegistry.CHIP_SLOT_2), store.rows.map { it.chipColor })
        assertEquals(listOf(0, 1), store.rows.map { it.slot })
    }

    @Test
    fun a_removal_without_a_hash_uses_the_row_in_the_slot() = runTest {
        registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 1, 1_000))

        val removed = registry.onEvent(event(SimChanged.Change.CHANGE_REMOVED, 1, 2_000, iccid = null))
        assertEquals(SimUpdate.REMOVED, removed)
        assertNull(store.rows.single().slot)
        assertEquals(2_000L, store.rows.single().lastSeenMs)
    }

    @Test
    fun changes_without_a_slot_are_skipped_and_others_ignored() = runTest {
        assertEquals(
            SimUpdate.SKIPPED,
            registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, -1, 1_000)),
        )
        assertEquals(SimUpdate.SKIPPED, registry.onEvent(event(SimChanged.Change.CHANGE_REMOVED, 0, 1_000)))
        assertEquals(
            SimUpdate.IGNORED,
            registry.onEvent(event(SimChanged.Change.CHANGE_ESIM_PROFILE_ADDED, 0, 1_000)),
        )
        assertEquals(
            SimUpdate.IGNORED,
            registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 0, 1_000).copy(sim_changed = null)),
        )
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun an_insert_without_a_valid_serial_number_hash_gets_a_stand_in_row() = runTest {
        assertEquals(SimUpdate.INSERTED, registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 0, 1_000, iccid = null)))
        val shortHash = IdHash(value_ = ByteArray(8).toByteString())

        assertEquals(
            SimUpdate.INSERTED,
            registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 1, 1_000, iccid = shortHash)),
        )

        assertEquals(listOf("slot:0" to 0, "slot:1" to 1), store.rows.map { it.iccidHash to it.slot })
    }

    @Test
    fun a_failing_store_is_logged_and_the_next_event_still_runs() = runTest {
        var fail = true
        val flaky = object : SimRowStore by store {
            override suspend fun upsert(row: SimRow): Long {
                if (fail) {
                    fail = false
                    error("disk full")
                }
                return store.upsert(row)
            }
        }
        val sims = SimRegistry(flaky) { message, _ -> warnings += message }

        sims.run(
            flowOf(
                event(SimChanged.Change.CHANGE_INSERTED, 0, 1_000, hash(1)),
                event(SimChanged.Change.CHANGE_INSERTED, 1, 2_000, hash(2)),
            ),
        )

        assertEquals(1, warnings.size)
        assertEquals(listOf("02".repeat(16)), store.rows.map { it.iccidHash })
    }

    private fun info(slot: Int, hash: IdHash?, present: Boolean = true) =
        SimInfo(slot = SimSlot(slot), present = present, iccidHash = hash, imsiHash = null, esim = false)

    @Test
    fun seeding_writes_one_row_per_present_sim_with_the_hash_only() = runTest {
        val taken = registry.seed(
            listOf(
                info(0, hash(1)),
                info(1, hash(2)),
                info(2, null, present = false),
                info(3, null),
                info(4, IdHash(value_ = ByteArray(8).toByteString())),
                SimInfo(SimSlot.DEVICE, present = true, iccidHash = hash(5), imsiHash = null, esim = false),
            ),
            atMs = 5_000,
        )

        // Two SIMs with a readable serial number, and two present SIMs whose serial number is
        // missing or not valid: those two get a stand-in row, so samples still have a SIM.
        assertEquals(4, taken)
        assertEquals(
            listOf("01".repeat(16) to 0, "02".repeat(16) to 1, "slot:3" to 3, "slot:4" to 4),
            store.rows.map { it.iccidHash to it.slot },
        )
        assertTrue(store.rows.all { it.active && it.firstSeenMs == 5_000L })
        assertEquals(1L, registry.simIdForSlot(SimSlot(0), 6_000))
    }

    @Test
    fun seeding_a_known_sim_keeps_its_row_colour_and_first_seen_time() = runTest {
        registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 1, 1_000, hash(1)))

        registry.seed(listOf(info(1, hash(1))), atMs = 9_000)

        val row = store.rows.single()
        assertEquals(1_000L, row.firstSeenMs)
        assertEquals(9_000L, row.lastSeenMs)
        assertEquals(SimRegistry.CHIP_SLOT_2, row.chipColor)
    }

    @Test
    fun seeding_never_removes_a_row() = runTest {
        registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 0, 1_000, hash(1)))

        assertEquals(0, registry.seed(listOf(info(0, null, present = false)), atMs = 2_000))

        assertEquals(0, store.rows.single().slot)
        assertTrue(store.rows.single().active)
    }

    @Test
    fun an_unreadable_sim_keeps_one_stand_in_row_and_a_real_row_is_never_replaced() = runTest {
        registry.seed(listOf(info(0, null)), atMs = 1_000)
        registry.seed(listOf(info(0, null)), atMs = 2_000)

        val stand = store.rows.single()
        assertEquals("slot:0", stand.iccidHash)
        assertEquals(1_000L, stand.firstSeenMs)
        assertEquals(2_000L, stand.lastSeenMs)
        assertEquals(stand.id, registry.simIdForSlot(SimSlot(0), 3_000))

        // A SIM with a real row whose serial number is hidden for one read keeps its real row.
        registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 1, 4_000, hash(7)))
        assertEquals(0, registry.seed(listOf(info(1, null)), atMs = 5_000))
        assertEquals(listOf("slot:0", "07".repeat(16)), store.rows.map { it.iccidHash })
    }

    @Test
    fun a_stand_in_row_takes_the_real_hash_and_keeps_its_id_when_it_becomes_readable() = runTest {
        registry.seed(listOf(info(0, null)), atMs = 1_000)
        val id = store.rows.single().id

        registry.seed(listOf(info(0, hash(1))), atMs = 9_000)

        val row = store.rows.single()
        assertEquals(id, row.id)
        assertEquals("01".repeat(16), row.iccidHash)
        assertEquals(1_000L, row.firstSeenMs)
        assertEquals(9_000L, row.lastSeenMs)
        assertEquals(0, row.slot)
        assertTrue(row.active)
    }

    @Test
    fun a_swap_event_after_a_stand_in_row_makes_a_new_row_and_frees_the_slot() = runTest {
        registry.seed(listOf(info(0, null)), atMs = 1_000)

        registry.onEvent(event(SimChanged.Change.CHANGE_ICCID_CHANGED, 0, 2_000, hash(2)))

        val stand = store.rows.first { it.iccidHash == "slot:0" }
        val real = store.rows.first { it.iccidHash == "02".repeat(16) }
        assertNull(stand.slot)
        assertEquals(0, real.slot)
        assertEquals(real.id, registry.simIdForSlot(SimSlot(0), 3_000))
    }

    @Test
    fun a_sim_change_without_a_readable_serial_number_starts_a_new_stand_in() = runTest {
        registry.seed(listOf(info(0, null)), atMs = 1_000)

        val update = registry.onEvent(event(SimChanged.Change.CHANGE_INSERTED, 0, 2_000, iccid = null))

        assertEquals(SimUpdate.INSERTED, update)
        assertEquals(2, store.rows.size)
        val old = store.rows.first { it.iccidHash == "slot:0" }
        val new = store.rows.first { it.iccidHash == "slot:0:2000" }
        assertNull(old.slot)
        assertEquals(0, new.slot)
        assertEquals(new.id, registry.simIdForSlot(SimSlot(0), 3_000))
        // Seeding again keeps the new stand-in and adds no row.
        registry.seed(listOf(info(0, null)), atMs = 4_000)
        assertEquals(2, store.rows.size)
    }

    @Test
    fun a_real_swap_after_seeding_still_moves_the_slot() = runTest {
        registry.seed(listOf(info(0, hash(1))), atMs = 1_000)

        assertEquals(SimUpdate.INSERTED, registry.onEvent(event(SimChanged.Change.CHANGE_ICCID_CHANGED, 0, 2_000, hash(2))))

        val old = store.rows.first { it.iccidHash == "01".repeat(16) }
        val new = store.rows.first { it.iccidHash == "02".repeat(16) }
        assertNull(old.slot)
        assertEquals(0, new.slot)
        assertEquals(new.id, registry.simIdForSlot(SimSlot(0), 3_000))
    }

    @Test
    fun following_the_slots_seeds_each_new_state_and_logs_a_failure() = runTest {
        var fail = true
        val flaky = object : SimRowStore by store {
            override suspend fun upsert(row: SimRow): Long {
                if (fail) {
                    fail = false
                    error("disk full")
                }
                return store.upsert(row)
            }
        }
        val sims = SimRegistry(flaky) { message, _ -> warnings += message }
        var now = 1_000L

        sims.follow(flowOf(listOf(info(0, hash(1))), listOf(info(0, hash(1))), listOf(info(1, hash(2))))) { now++ }

        assertEquals(1, warnings.size)
        assertEquals(listOf("02".repeat(16) to 1), store.rows.map { it.iccidHash to it.slot })
    }
}
