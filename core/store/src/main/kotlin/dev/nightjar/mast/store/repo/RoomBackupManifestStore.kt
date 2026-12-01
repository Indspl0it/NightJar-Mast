package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.core.api.store.BackupManifestStore
import dev.nightjar.mast.store.api.BackupDao
import dev.nightjar.mast.store.api.BackupRow
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The modem partition backups over the `backups` table of the encrypted store.
 *
 * Ordering: [list] gives the newest backup first, by backup time and then by ID.
 *
 * A row that cannot be read back as a [BackupManifest] (for example a hash that is not 64 lower-case
 * hexadecimal characters) is left out of [list]. When the newest backup of a partition is such a
 * row, [latest] gives null and never an older backup: a revert from a stale backup could write an
 * old modem state, so a caller that finds no usable newest backup must refuse the change.
 */
@Singleton
class RoomBackupManifestStore internal constructor(
    private val backups: BackupDao,
) : BackupManifestStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db.backupDao())

    override suspend fun add(manifest: BackupManifest): Long = backups.insert(
        BackupRow(
            partition = manifest.partition,
            sha256 = manifest.sha256,
            sizeBytes = manifest.sizeBytes,
            tsMs = manifest.tsMs,
            location = manifest.location,
            modemBuild = manifest.modemBuild,
            verifiedMs = manifest.verifiedMs,
            exportedMs = manifest.exportedMs,
        ),
    )

    override suspend fun list(): List<BackupManifest> = backups.observeAll().first().mapNotNull { it.toManifest() }

    override suspend fun latest(partition: String): BackupManifest? = backups.latest(partition)?.toManifest()

    override suspend fun markVerified(id: Long, atMs: Long) {
        backups.markVerified(id, atMs)
    }

    override suspend fun markExported(id: Long, atMs: Long) {
        backups.markExported(id, atMs)
    }

    private fun BackupRow.toManifest(): BackupManifest? = try {
        BackupManifest(
            id = id,
            partition = partition,
            sha256 = sha256,
            sizeBytes = sizeBytes,
            tsMs = tsMs,
            location = location,
            modemBuild = modemBuild,
            verifiedMs = verifiedMs,
            exportedMs = exportedMs,
        )
    } catch (e: IllegalArgumentException) {
        null
    }
}
