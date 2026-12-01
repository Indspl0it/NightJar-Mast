package dev.nightjar.mast.store.repo

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.store.api.BackupRow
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
class RoomBackupManifestStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomBackupManifestStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomBackupManifestStore(db)
    }

    @After
    fun tearDown() = db.close()

    private fun manifest(partition: String = "modemst1", tsMs: Long = 1_000L, fill: Char = 'a') = BackupManifest(
        partition = partition,
        sha256 = fill.toString().repeat(64),
        sizeBytes = 2_097_152L,
        tsMs = tsMs,
        location = "backups/$partition-$tsMs.img",
        modemBuild = "MPSS.TEST.1",
    )

    @Test
    fun `add gives a new ID and list reads every field back`() = runTest {
        val value = manifest()

        val id = store.add(value)

        assertThat(id).isGreaterThan(0L)
        assertThat(store.list()).containsExactly(value.copy(id = id))
    }

    @Test
    fun `add ignores the ID of the manifest`() = runTest {
        val first = store.add(manifest().copy(id = 500L))
        val second = store.add(manifest(tsMs = 2_000L).copy(id = 500L))

        assertThat(first).isNotEqualTo(second)
        assertThat(store.list().map { it.id }).containsExactly(second, first).inOrder()
    }

    @Test
    fun `list gives the newest first, then the higher ID`() = runTest {
        val old = store.add(manifest(tsMs = 1_000L))
        val newA = store.add(manifest(partition = "modemst2", tsMs = 3_000L))
        val newB = store.add(manifest(partition = "fsg", tsMs = 3_000L))

        assertThat(store.list().map { it.id }).containsExactly(newB, newA, old).inOrder()
    }

    @Test
    fun `latest gives the newest backup of one partition`() = runTest {
        store.add(manifest(tsMs = 1_000L))
        val newest = store.add(manifest(tsMs = 5_000L, fill = 'b'))
        store.add(manifest(partition = "modemst2", tsMs = 9_000L))

        assertThat(store.latest("modemst1")?.id).isEqualTo(newest)
        assertThat(store.latest("modemst1")?.sha256).isEqualTo("b".repeat(64))
        assertThat(store.latest("persist")).isNull()
    }

    @Test
    fun `markVerified and markExported set the times and ignore unknown IDs`() = runTest {
        val id = store.add(manifest())

        store.markVerified(id, 7_000L)
        store.markExported(id, 8_000L)
        store.markVerified(id + 100, 1L)
        store.markExported(id + 100, 1L)

        val stored = store.latest("modemst1")
        assertThat(stored?.verifiedMs).isEqualTo(7_000L)
        assertThat(stored?.exportedMs).isEqualTo(8_000L)
        assertThat(store.list()).hasSize(1)
    }

    @Test
    fun `a corrupt newest row hides the partition from latest and never gives an older backup`() = runTest {
        store.add(manifest(tsMs = 1_000L))
        db.backupDao().insert(
            BackupRow(
                partition = "modemst1",
                sha256 = "NOT-A-HASH",
                sizeBytes = 1L,
                tsMs = 2_000L,
                location = "backups/bad.img",
            ),
        )

        assertThat(store.latest("modemst1")).isNull()
        assertThat(store.list().map { it.tsMs }).containsExactly(1_000L)
    }
}
