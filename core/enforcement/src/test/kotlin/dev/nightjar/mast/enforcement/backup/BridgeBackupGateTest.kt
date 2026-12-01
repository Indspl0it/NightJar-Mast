package dev.nightjar.mast.enforcement.backup

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.store.FakeBackupManifestStore
import dev.nightjar.mast.core.api.model.entity.BackupManifest
import kotlinx.coroutines.test.runTest
import org.junit.Test

class BridgeBackupGateTest {
    private val store = FakeBackupManifestStore()
    private var build: String? = "MPSS.TEST.1.0-00001\u0000"
    private val gate = BridgeBackupGate(BackupPartitionList { listOf("modemst1", "modemst2") }, store) { build }

    private fun row(partition: String, folder: String, verified: Boolean = true, modemBuild: String? = null) =
        BackupManifest(
            partition = partition,
            sha256 = (if (partition == "modemst1") "a" else "b").repeat(64),
            sizeBytes = if (partition == "modemst1") 2_097_152L else 4_096L,
            tsMs = 99L,
            location = "bridge:$folder/$partition.img",
            modemBuild = modemBuild,
            verifiedMs = if (verified) 100L else null,
        )

    @Test
    fun theNewestCompleteBridgeBackupIsValid() = runTest {
        store.add(row("modemst1", "1000"))
        store.add(row("modemst2", "1000"))
        store.add(row("modemst1", "2000")) // newer, but modemst2 is missing

        val validity = gate.validity()
        assertThat(validity).isInstanceOf(BackupValidity.Valid::class.java)
        assertThat((validity as BackupValidity.Valid).set.tsMs).isEqualTo(1000L)
        assertThat(validity.set.modemBuild).isEqualTo("MPSS.TEST.1.0-00001")
    }

    @Test
    fun aFolderWithAnAttemptSuffixUsesTheTimeWithoutTheSuffix() = runTest {
        store.add(row("modemst1", "1000-1"))
        store.add(row("modemst2", "1000-1"))

        val validity = gate.validity() as BackupValidity.Valid
        assertThat(validity.set.tsMs).isEqualTo(1000L)
    }

    @Test
    fun aRowWithABadHashCannotBeStoredSoTheGateNeverSeesOne() {
        // The manifest model rejects a bad hash, so a bad row cannot reach the gate. The gate only
        // checks the hash again as a second line of defence.
        val failure = runCatching { row("modemst1", "1000").copy(sha256 = "xyz") }.exceptionOrNull()
        assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun noValidBackupWhenARowIsMissingOrNotVerified() = runTest {
        assertThat(gate.validity()).isEqualTo(BackupValidity.Missing)

        store.add(row("modemst1", "1000"))
        store.add(row("modemst2", "1000", verified = false))
        assertThat(gate.validity()).isEqualTo(BackupValidity.Incomplete("modemst2"))
    }

    @Test
    fun anAppCopyDoesNotCountAsABridgeBackup() = runTest {
        store.add(row("modemst1", "1000").copy(location = "/data/user/0/app/files/backup/1000/modemst1.img"))
        store.add(row("modemst2", "1000").copy(location = "/data/user/0/app/files/backup/1000/modemst2.img"))
        assertThat(gate.validity()).isEqualTo(BackupValidity.Missing)
    }

    @Test
    fun anUnknownBuildOrAnotherBuildIsNotValid() = runTest {
        store.add(row("modemst1", "1000", modemBuild = "MPSS.OLD"))
        store.add(row("modemst2", "1000", modemBuild = "MPSS.OLD"))
        assertThat(gate.validity()).isEqualTo(BackupValidity.BuildChanged("MPSS.OLD"))

        build = null
        assertThat(gate.validity()).isEqualTo(BackupValidity.BuildUnknown)
    }

    @Test
    fun noPartitionsMeansNoBackup() = runTest {
        val empty = BridgeBackupGate(BackupPartitionList { emptyList() }, store) { build }
        assertThat(empty.validity()).isEqualTo(BackupValidity.NoPartitions)
    }
}
