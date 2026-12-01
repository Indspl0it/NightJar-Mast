package dev.nightjar.mast.enforcement.backup

import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.BackupManifestStore
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Takes the modem partition backup that must exist before any modem settings write, keeps its
 * manifest and tells whether a valid backup exists for the current modem build.
 *
 * A run:
 * 1. Reads the modem build and the partition list of the device profile. Without a build or a
 *    partition, it stops.
 * 2. Checks that the free space is at least the total partition size plus [SPACE_MARGIN_BYTES].
 * 3. Copies each partition through the bridge into a new folder in app-private storage.
 * 4. Reads each copy again and compares its SHA-256 and size with the values that the bridge read.
 * 5. Only when every partition passed, stores one verified manifest per partition (partition,
 *    SHA-256, size, time, location, modem build).
 * Any failure stops the run, removes the incomplete folder and leaves no valid backup, so no
 * modem settings write can start. The reason is in [flow].
 *
 * A backup is valid for a write only when every profile partition has a verified manifest from
 * the same run, for the current modem build, and its file still has the stored size. After a
 * change of the modem build the old backup stays, but it is no longer valid, and [ensureForWrite]
 * takes a new one before the next write.
 *
 * The images stay in app-private storage. This class never uploads or exports them. A verified
 * backup on the phone is enough for a write: a copy off the phone is optional and gates nothing.
 *
 * Runs are one at a time.
 */
class BackupOrchestrator @Inject constructor(
    private val partitions: BackupPartitionList,
    private val copier: PartitionCopier,
    private val sizes: PartitionSizes,
    private val builds: ModemBuildSource,
    private val storage: BackupStorage,
    private val store: BackupManifestStore,
    private val clock: Clock,
) : BackupValidityReader {
    private val mutex = Mutex()
    private val flowState = MutableStateFlow<BackupFlowState>(BackupFlowState.Idle)

    /** The state of the backup flow. */
    val flow: StateFlow<BackupFlowState> = flowState.asStateFlow()

    /** Whether a valid backup exists for the current modem build. It changes nothing. */
    override suspend fun validity(): BackupValidity {
        val parts = partitions.partitions()
        if (parts.isEmpty()) return BackupValidity.NoPartitions
        val build = currentBuild() ?: return BackupValidity.BuildUnknown
        val latest = try {
            parts.map { it to store.latest(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return BackupValidity.Unreadable
        }
        if (latest.all { it.second == null }) return BackupValidity.Missing
        latest.firstNotNullOfOrNull { (_, m) -> m?.takeIf { it.modemBuild != build } }?.let {
            return BackupValidity.BuildChanged(it.modemBuild)
        }
        val ts = latest.firstNotNullOf { it.second }.tsMs
        val items = ArrayList<BackupManifest>(latest.size)
        for ((partition, m) in latest) {
            if (m == null || m.verifiedMs == null || m.tsMs != ts) return BackupValidity.Incomplete(partition)
            if (safe { storage.sizeOf(File(m.location)) } != m.sizeBytes) return BackupValidity.Incomplete(partition)
            items += m
        }
        return BackupValidity.Valid(BackupSet(build, ts, items))
    }

    /**
     * Gives a valid backup for a modem settings write: the current one, or a new one when there is
     * none (also after a modem build change). Returns the validity after the run.
     */
    suspend fun ensureForWrite(): BackupValidity {
        val now = validity()
        if (now is BackupValidity.Valid) return now
        run()
        return validity()
    }

    /** Takes a new backup. See the class description. Returns the final flow state. */
    suspend fun run(): BackupFlowState = mutex.withLock {
        val result = runLocked()
        flowState.value = result
        result
    }

    private suspend fun runLocked(): BackupFlowState {
        val parts = partitions.partitions()
        if (parts.isEmpty()) return failed(BackupFailure.NO_PARTITIONS)
        if (parts.size > MAX_PARTITIONS || parts.toSet().size != parts.size || parts.any { !NAME.matches(it) }) {
            return failed(BackupFailure.BAD_PARTITION_NAME)
        }
        val build = currentBuild() ?: return failed(BackupFailure.BUILD_UNKNOWN)

        var total = 0L
        for (p in parts) {
            val size = safe { sizes.sizeOf(p) }?.takeIf { it >= 0 } ?: return failed(BackupFailure.SIZE_UNKNOWN, p)
            total = if (total > Long.MAX_VALUE - size) Long.MAX_VALUE else total + size
        }
        val free = safe { storage.freeBytes() } ?: return failed(BackupFailure.SPACE_UNKNOWN)
        val needed = if (total > Long.MAX_VALUE - SPACE_MARGIN_BYTES) Long.MAX_VALUE else total + SPACE_MARGIN_BYTES
        if (free < needed) return failed(BackupFailure.LOW_SPACE)

        val ts = clock.wallMs()
        val dir = File(storage.root, "$ts")
        if (safe { storage.makeDir(dir) } != true) return failed(BackupFailure.FOLDER_FAILED)
        try {
            val copies = ArrayList<PartitionCopyResult.Copied>(parts.size)
            for ((index, p) in parts.withIndex()) {
                flowState.value = BackupFlowState.Running(p, index, parts.size)
                val copy = when (val r = safe { copier.copy(p, dir) } ?: PartitionCopyResult.Failed("error")) {
                    is PartitionCopyResult.Failed -> return discard(dir, BackupFailure.READ_FAILED, p, detailKey(r.reason))
                    is PartitionCopyResult.Copied -> r
                }
                if (copy.file.absoluteFile.normalize().parentFile != dir.absoluteFile.normalize()) {
                    return discard(dir, BackupFailure.OUTSIDE_PRIVATE_STORAGE, p)
                }
                val hash = safe { storage.sha256(copy.file) }
                val size = safe { storage.sizeOf(copy.file) }
                if (hash == null || hash != copy.sha256.lowercase() || size != copy.sizeBytes) {
                    return discard(dir, BackupFailure.HASH_MISMATCH, p)
                }
                copies += copy
            }
            val verifiedAt = clock.wallMs()
            val items = ArrayList<BackupManifest>(copies.size)
            for ((p, copy) in parts.zip(copies)) {
                val manifest = try {
                    BackupManifest(
                        partition = p,
                        sha256 = copy.sha256.lowercase(),
                        sizeBytes = copy.sizeBytes,
                        tsMs = ts,
                        location = copy.file.absolutePath,
                        modemBuild = build,
                        verifiedMs = verifiedAt,
                    )
                } catch (_: IllegalArgumentException) {
                    return discard(dir, BackupFailure.HASH_MISMATCH, p)
                }
                val id = safe { store.add(manifest) } ?: return discard(dir, BackupFailure.STORE_FAILED, p)
                items += manifest.copy(id = id)
            }
            return BackupFlowState.Done(BackupSet(build, ts, items))
        } catch (e: CancellationException) {
            withContext(NonCancellable) { safe { storage.discard(dir) } }
            flowState.value = BackupFlowState.Idle
            throw e
        }
    }

    private suspend fun currentBuild(): String? = safe { builds.currentBuild() }?.trim()?.takeIf { it.isNotEmpty() }

    private suspend fun discard(dir: File, failure: BackupFailure, partition: String, detail: String? = null): BackupFlowState {
        safe { storage.discard(dir) }
        return failed(failure, partition, detail)
    }

    private fun failed(failure: BackupFailure, partition: String? = null, detail: String? = null) =
        BackupFlowState.Failed(failure, partition, detail)

    /** Runs [block]; an exception other than cancellation gives null. */
    private inline fun <T> safe(block: () -> T?): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    companion object {
        /** The free space above the total partition size that a run needs: 64 MiB. */
        const val SPACE_MARGIN_BYTES: Long = 64L * 1024L * 1024L

        /** The most partitions that one backup copies. */
        const val MAX_PARTITIONS: Int = 32

        private val NAME = Regex("^[a-z0-9_]{1,32}$")
        private val DETAIL = Regex("^[a-z0-9_]{1,32}$")

        /** A copier reason as a short key; anything else becomes `error`, so no identifier reaches the screen. */
        internal fun detailKey(reason: String): String = reason.takeIf { DETAIL.matches(it) } ?: "error"
    }
}
