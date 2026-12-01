package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.core.api.store.BackupManifestStore
import dev.nightjar.mast.enforcement.backup.BackupSet
import dev.nightjar.mast.enforcement.backup.BackupValidity
import dev.nightjar.mast.enforcement.backup.BackupValidityReader
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ModemBackupSyncTest {
    private class Store(initial: List<BackupManifest> = emptyList()) : BackupManifestStore {
        val rows = initial.toMutableList()

        override suspend fun add(manifest: BackupManifest): Long {
            rows += manifest
            return rows.size.toLong()
        }

        override suspend fun list(): List<BackupManifest> = rows.toList()

        override suspend fun latest(partition: String): BackupManifest? = rows.lastOrNull { it.partition == partition }

        override suspend fun markVerified(id: Long, atMs: Long) = Unit

        override suspend fun markExported(id: Long, atMs: Long) = Unit
    }

    private fun manifest(partition: String, ts: Long) = BackupManifest(
        partition = partition,
        sha256 = partition.first().toString().repeat(64).lowercase().replace(Regex("[^0-9a-f]"), "a"),
        sizeBytes = 4_096,
        tsMs = ts,
        location = "bridge:$ts/$partition.img",
        modemBuild = "MPSS.TEST.1",
    )

    private fun valid(vararg items: BackupManifest) =
        BackupValidityReader { BackupValidity.Valid(BackupSet("MPSS.TEST.1", items.first().tsMs, items.toList())) }

    @Test
    fun `the writer backup is added when the list does not have it`() = runTest {
        val store = Store()
        BridgeModemBackupSync(valid(manifest("modemst1", 10), manifest("fsg", 10)), store).sync()
        assertThat(store.rows.map { it.partition }).containsExactly("modemst1", "fsg")
    }

    @Test
    fun `rows that the list has are not added again`() = runTest {
        val store = Store(listOf(manifest("modemst1", 10)))
        BridgeModemBackupSync(valid(manifest("modemst1", 10), manifest("fsg", 10)), store).sync()
        assertThat(store.rows.map { it.partition to it.tsMs }).containsExactly("modemst1" to 10L, "fsg" to 10L)
    }

    @Test
    fun `no writer backup adds nothing`() = runTest {
        val store = Store()
        // The bridge answered with no backup: the empty list is the whole truth.
        assertThat(BridgeModemBackupSync({ BackupValidity.Missing }, store).sync()).isTrue()
        // The bridge did not answer: the list may miss a backup that exists.
        assertThat(BridgeModemBackupSync({ BackupValidity.Unreadable }, store).sync()).isFalse()
        assertThat(store.rows).isEmpty()
    }
}
