package dev.nightjar.mast.store.repo

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.store.AnalyzerCheckpoint
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.AnalyzerStateRow
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomAnalyzerStateStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomAnalyzerStateStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomAnalyzerStateStore(db)
    }

    @After
    fun tearDown() = db.close()

    private fun checkpoint(
        id: String = "paging_storm",
        version: Int = 1,
        sim: SimSlot = SimSlot(0),
        state: ByteArray = byteArrayOf(1, 2, 3),
        lastSeq: Long = 42L,
        savedMs: Long = 1_000L,
    ) = AnalyzerCheckpoint(id, version, sim, state, lastSeq, savedMs)

    @Test
    fun `put then get gives the same checkpoint`() = runTest {
        val value = checkpoint()

        store.put(value)

        assertThat(store.get("paging_storm", 1, SimSlot(0))).isEqualTo(value)
        assertThat(store.get("paging_storm", 1, SimSlot(1))).isNull()
        assertThat(store.get("other", 1, SimSlot(0))).isNull()
    }

    @Test
    fun `put replaces the checkpoint of the same analyzer, version and SIM`() = runTest {
        store.put(checkpoint(state = byteArrayOf(1), lastSeq = 1L))
        val newer = checkpoint(state = byteArrayOf(9, 9), lastSeq = 77L, savedMs = 2_000L)

        store.put(newer)

        assertThat(store.get("paging_storm", 1, SimSlot(0))).isEqualTo(newer)
    }

    @Test
    fun `a device-wide checkpoint is kept apart from the SIM checkpoints`() = runTest {
        val device = checkpoint(sim = SimSlot.DEVICE, state = byteArrayOf(5))
        val sim1 = checkpoint(sim = SimSlot(1), state = byteArrayOf(6))
        store.put(device)
        store.put(sim1)

        assertThat(store.get("paging_storm", 1, SimSlot.DEVICE)).isEqualTo(device)
        assertThat(store.get("paging_storm", 1, SimSlot(1))).isEqualTo(sim1)
        assertThat(store.get("paging_storm", 1, SimSlot(0))).isNull()
    }

    @Test
    fun `a new version replaces the earlier one and the earlier version reads as none`() = runTest {
        store.put(checkpoint(version = 1))
        val v2 = checkpoint(version = 2, state = byteArrayOf(7))

        store.put(v2)

        assertThat(store.get("paging_storm", 2, SimSlot(0))).isEqualTo(v2)
        assertThat(store.get("paging_storm", 1, SimSlot(0))).isNull()
    }

    @Test
    fun `delete removes every checkpoint of the analyzer and counts them`() = runTest {
        store.put(checkpoint(sim = SimSlot(0)))
        store.put(checkpoint(sim = SimSlot(1)))
        store.put(checkpoint(sim = SimSlot.DEVICE))
        val other = checkpoint(id = "other")
        store.put(other)

        assertThat(store.delete("paging_storm")).isEqualTo(3)

        assertThat(store.get("paging_storm", 1, SimSlot(0))).isNull()
        assertThat(store.get("other", 1, SimSlot(0))).isEqualTo(other)
        assertThat(store.delete("paging_storm")).isEqualTo(0)
    }

    @Test
    fun `the stored state is a copy, so later changes to the caller array do not leak in`() = runTest {
        val bytes = byteArrayOf(1, 2, 3)
        store.put(checkpoint(state = bytes))
        bytes[0] = 99

        assertThat(store.get("paging_storm", 1, SimSlot(0))?.state).isEqualTo(byteArrayOf(1, 2, 3))
    }

    @Test
    fun `a row with no last sequence number reads as no checkpoint`() = runTest {
        db.analyzerStateDao().upsert(
            AnalyzerStateRow(
                analyzerId = "paging_storm",
                simId = 0L,
                analyzerVersion = 1,
                state = Blob.of(byteArrayOf(1)),
                lastSeq = null,
                checkpointMs = 5L,
            ),
        )

        assertThat(store.get("paging_storm", 1, SimSlot(0))).isNull()
    }
}
