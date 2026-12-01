package dev.nightjar.mast.enforcement.backup

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeClock
import dev.nightjar.mast.core.api.fakes.store.FakeBackupManifestStore
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupOrchestratorTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val partitionNames = listOf("modemst1", "modemst2", "fsg", "fsc", "persist", "devinfo", "modem_a", "modem_b")
    private val content = partitionNames.associateWith { name -> ByteArray(1024) { (it + name.length).toByte() } }

    private var parts = partitionNames
    private var build: String? = "MPSS.TEST.1.0-00001"
    private var free: Long? = 10L * 1024 * 1024 * 1024
    private var sizeOverride: Map<String, Long?> = emptyMap()

    /** Partition to the behaviour of the copier. */
    private val copyFaults = HashMap<String, String>()
    private val copied = ArrayList<String>()

    private val clock = FakeClock()
    private val store = FakeBackupManifestStore()
    private val root by lazy { folder.newFolder("backup") }
    private val storage by lazy {
        object : BackupStorage by FileBackupStorage(root, Dispatchers.Unconfined) {
            override suspend fun freeBytes(): Long? = free
        }
    }

    private val copier = PartitionCopier { partition, dest ->
        copied += partition
        val bytes = content.getValue(partition)
        when (copyFaults[partition]) {
            "fail" -> PartitionCopyResult.Failed("read_error")
            "fail_with_text" -> PartitionCopyResult.Failed("Error at /dev/block/by-name/x for IMSI 001010000000001")
            "throw" -> throw IllegalStateException("bridge gone")
            "outside" -> {
                val other = File(folder.root, "$partition.img").apply { writeBytes(bytes) }
                PartitionCopyResult.Copied(other, sha(bytes), bytes.size.toLong())
            }
            "bad_hash" -> {
                val file = File(dest, "$partition.img").apply { writeBytes(bytes) }
                PartitionCopyResult.Copied(file, sha(byteArrayOf(1, 2, 3)), bytes.size.toLong())
            }
            "short" -> {
                val file = File(dest, "$partition.img").apply { writeBytes(bytes.copyOf(bytes.size - 1)) }
                PartitionCopyResult.Copied(file, sha(bytes), bytes.size.toLong())
            }
            else -> {
                val file = File(dest, "$partition.img").apply { writeBytes(bytes) }
                PartitionCopyResult.Copied(file, sha(bytes).uppercase(), bytes.size.toLong())
            }
        }
    }

    private fun orchestrator() = BackupOrchestrator(
        partitions = { parts },
        copier = copier,
        sizes = { p -> if (p in sizeOverride) sizeOverride[p] else content[p]?.size?.toLong() },
        builds = { build },
        storage = storage,
        store = store,
        clock = clock,
    )

    // ----- A complete run.

    @Test
    fun aRunCopiesHashesVerifiesAndStoresTheManifest() = runTest {
        val o = orchestrator()

        val result = o.run()

        val done = result as BackupFlowState.Done
        assertThat(done.set.items.map { it.partition }).isEqualTo(partitionNames)
        assertThat(copied).isEqualTo(partitionNames)
        val manifests = store.list()
        assertThat(manifests).hasSize(partitionNames.size)
        for (m in manifests) {
            assertThat(m.sha256).isEqualTo(sha(content.getValue(m.partition)))
            assertThat(m.sizeBytes).isEqualTo(1024L)
            assertThat(m.modemBuild).isEqualTo("MPSS.TEST.1.0-00001")
            assertThat(m.verifiedMs).isNotNull()
            assertThat(m.tsMs).isEqualTo(FakeClock.DEFAULT_WALL_MS)
            assertThat(File(m.location).canonicalPath).startsWith(root.canonicalPath + File.separator)
        }
        assertThat(o.validity()).isInstanceOf(BackupValidity.Valid::class.java)
        assertThat(o.flow.value).isEqualTo(result)
    }

    // ----- Failures leave no valid backup and give the reason.

    @Test
    fun aReadFailureStopsTheRunAndKeepsNothing() = runTest {
        copyFaults["fsg"] = "fail"
        val o = orchestrator()

        val result = o.run()

        assertThat(result).isEqualTo(BackupFlowState.Failed(BackupFailure.READ_FAILED, "fsg", "read_error"))
        assertThat(store.list()).isEmpty()
        assertThat(root.listFiles()!!.toList()).isEmpty()
        assertThat(o.validity()).isEqualTo(BackupValidity.Missing)
    }

    @Test
    fun aCopierThatThrowsIsAReadFailure() = runTest {
        copyFaults["modemst2"] = "throw"

        val result = orchestrator().run()

        assertThat(result).isEqualTo(BackupFlowState.Failed(BackupFailure.READ_FAILED, "modemst2", "error"))
    }

    @Test
    fun aCopierReasonWithFreeTextNeverReachesTheScreen() = runTest {
        copyFaults["modemst1"] = "fail_with_text"

        val result = orchestrator().run() as BackupFlowState.Failed

        assertThat(result.detail).isEqualTo("error")
    }

    @Test
    fun lowFreeSpaceStopsTheRunBeforeAnyCopy() = runTest {
        // Total size of 8 partitions of 1 KiB, plus the 64 MiB margin, less one byte.
        free = 8L * 1024 + BackupOrchestrator.SPACE_MARGIN_BYTES - 1

        val result = orchestrator().run()

        assertThat(result).isEqualTo(BackupFlowState.Failed(BackupFailure.LOW_SPACE))
        assertThat(copied).isEmpty()
    }

    @Test
    fun exactlyEnoughSpaceIsEnough() = runTest {
        free = 8L * 1024 + BackupOrchestrator.SPACE_MARGIN_BYTES

        assertThat(orchestrator().run()).isInstanceOf(BackupFlowState.Done::class.java)
    }

    @Test
    fun unknownSizeSpaceOrBuildStopsTheRun() = runTest {
        sizeOverride = mapOf("persist" to null)
        assertThat(orchestrator().run()).isEqualTo(BackupFlowState.Failed(BackupFailure.SIZE_UNKNOWN, "persist"))

        sizeOverride = emptyMap()
        free = null
        assertThat(orchestrator().run()).isEqualTo(BackupFlowState.Failed(BackupFailure.SPACE_UNKNOWN))

        free = 10L * 1024 * 1024 * 1024
        build = "  "
        assertThat(orchestrator().run()).isEqualTo(BackupFlowState.Failed(BackupFailure.BUILD_UNKNOWN))
        assertThat(copied).isEmpty()
    }

    @Test
    fun aBadPartitionListStopsTheRun() = runTest {
        parts = emptyList()
        assertThat(orchestrator().run()).isEqualTo(BackupFlowState.Failed(BackupFailure.NO_PARTITIONS))

        parts = listOf("modemst1", "../data")
        assertThat(orchestrator().run()).isEqualTo(BackupFlowState.Failed(BackupFailure.BAD_PARTITION_NAME))

        parts = listOf("modemst1", "modemst1")
        assertThat(orchestrator().run()).isEqualTo(BackupFlowState.Failed(BackupFailure.BAD_PARTITION_NAME))
    }

    @Test
    fun aCopyWithTheWrongHashOrSizeIsNotKept() = runTest {
        copyFaults["fsc"] = "bad_hash"
        assertThat(orchestrator().run()).isEqualTo(BackupFlowState.Failed(BackupFailure.HASH_MISMATCH, "fsc"))

        copyFaults.clear()
        copyFaults["devinfo"] = "short"
        assertThat(orchestrator().run()).isEqualTo(BackupFlowState.Failed(BackupFailure.HASH_MISMATCH, "devinfo"))
        assertThat(store.list()).isEmpty()
    }

    @Test
    fun aCopyOutsideTheBackupFolderIsRefused() = runTest {
        copyFaults["modem_a"] = "outside"

        val result = orchestrator().run()

        assertThat(result).isEqualTo(BackupFlowState.Failed(BackupFailure.OUTSIDE_PRIVATE_STORAGE, "modem_a"))
        assertThat(store.list()).isEmpty()
    }

    // ----- Validity for a write.

    @Test
    fun aModemBuildChangeKeepsTheOldBackupButMakesItInvalid() = runTest {
        val o = orchestrator()
        o.run()
        build = "MPSS.TEST.2.0-00001"

        assertThat(o.validity()).isEqualTo(BackupValidity.BuildChanged("MPSS.TEST.1.0-00001"))
        assertThat(store.list()).hasSize(partitionNames.size)

        clock.advanceMs(60_000)
        val after = o.ensureForWrite()

        assertThat(after).isInstanceOf(BackupValidity.Valid::class.java)
        assertThat((after as BackupValidity.Valid).set.modemBuild).isEqualTo("MPSS.TEST.2.0-00001")
        // The old backup is still in the manifest.
        assertThat(store.list()).hasSize(2 * partitionNames.size)
    }

    @Test
    fun ensureForWriteDoesNotRunAgainWhenTheBackupIsValid() = runTest {
        val o = orchestrator()
        o.run()
        copied.clear()

        assertThat(o.ensureForWrite()).isInstanceOf(BackupValidity.Valid::class.java)
        assertThat(copied).isEmpty()
    }

    @Test
    fun aMissingFileOrANewPartitionMakesTheBackupIncomplete() = runTest {
        val o = orchestrator()
        o.run()

        File(store.latest("fsg")!!.location).delete()
        assertThat(o.validity()).isEqualTo(BackupValidity.Incomplete("fsg"))

        parts = partitionNames + "modem_c"
        assertThat(o.validity()).isEqualTo(BackupValidity.Incomplete("fsg"))
    }

    @Test
    fun unknownStatesAreNeverValid() = runTest {
        val o = orchestrator()
        assertThat(o.validity()).isEqualTo(BackupValidity.Missing)

        build = null
        assertThat(o.validity()).isEqualTo(BackupValidity.BuildUnknown)

        parts = emptyList()
        assertThat(o.validity()).isEqualTo(BackupValidity.NoPartitions)
    }

    @Test
    fun aVerifiedBackupThatWasNeverCopiedOffThePhoneIsValid() = runTest {
        val o = orchestrator()
        o.run()

        assertThat(store.list().all { it.exportedMs == null }).isTrue()
        assertThat(o.validity()).isInstanceOf(BackupValidity.Valid::class.java)
    }

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
