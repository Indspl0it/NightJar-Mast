package dev.nightjar.mast.app.wiring.devexport

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.app.wiring.recorder3.EncryptedSliceFiles
import dev.nightjar.mast.enforcement.backup.ModemBuildSource
import dev.nightjar.mast.recorder.devexport.DevExportAssembler
import dev.nightjar.mast.recorder.devexport.DevExportShare
import dev.nightjar.mast.store.api.EncryptedFiles
import dev.nightjar.mast.store.api.ExportLogDao
import dev.nightjar.mast.store.api.RawDao
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.export.bundle.ShareHelper
import dev.nightjar.mast.store.export.qmdl.QmdlFilterMode
import dev.nightjar.mast.store.export.qmdl.QmdlSliceExporter
import dev.nightjar.mast.store.lock.AppLockManager
import dev.nightjar.mast.store.lock.LockState
import dev.nightjar.mast.store.lock.SensitiveOperation
import kotlinx.coroutines.Dispatchers
import java.io.File
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the developer export of the recorder and the QMDL slice exporter of the store.
 *
 * - The recorder tables come from the encrypted store, read through its open helper, and are
 *   copied into a plaintext file in the no-backup folder.
 * - The QMDL slices come from the slice exporter, always filtered.
 * - The unmasked export asks for the app lock when it is on.
 * - Each export is a row of the `exports` table, and the zip goes to the share sheet from the
 *   export folder, which is the only folder that the file provider shares.
 */
@Module
@InstallIn(SingletonComponent::class)
object DevExportWiringModule {

    @Provides
    @Singleton
    fun qmdlSliceExporter(@ApplicationContext context: Context, raw: RawDao, files: EncryptedFiles): QmdlSliceExporter =
        QmdlSliceExporter(raw, files, File(File(context.dataDir, FILES_DIR), EncryptedSliceFiles.FOLDER))

    @Provides
    @Singleton
    fun devExportAssembler(
        @ApplicationContext context: Context,
        database: Provider<NightJarDatabase>,
        slices: Provider<QmdlSliceExporter>,
        lock: AppLockManager,
        exportLog: ExportLogDao,
        modemBuild: ModemBuildSource,
        profile: Provider<MatchedDeviceProfile>,
    ): DevExportAssembler = DevExportAssembler(
        tables = StoreRecorderTables(
            store = { sql, args -> database.get().openHelper.readableDatabase.query(sql, args) },
            io = Dispatchers.IO,
        ),
        slices = QmdlDevSliceSource { fromMs, toMs ->
            slices.get().select(fromMs, toMs, emptySet(), QmdlFilterMode.IDENTIFIERS_REMOVED).files
        },
        info = AppDevExportInfo(
            schemaVersion = NightJarDatabase.VERSION,
            appVersion = { appVersion(context) },
            deviceModel = { Build.MODEL?.takeIf { it.isNotBlank() } ?: UNKNOWN },
            modemBuild = { modemBuild.currentBuild() },
            profile = { profile.get().profile?.let { it.profile to it.version } },
        ),
        lock = AppDevExportLock(
            lockOn = { lock.state.value != LockState.Off },
            freshAuth = { lock.requireFreshAuth(SensitiveOperation.UNREDACTED_EXPORT) },
        ),
        log = StoreDevExportLog { row -> exportLog.insertExport(row) },
        share = DevExportShare { file ->
            context.startActivity(ShareHelper.shareIntent(context, file).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        },
        // The same path as noBackupFilesDir, built without disk access: the assembler makes the
        // folder on its own thread.
        tempDir = File(context.dataDir, NO_BACKUP_DIR),
        exportDir = ShareHelper.exportDir(context),
    )

    private fun appVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: UNKNOWN
    } catch (_: PackageManager.NameNotFoundException) {
        UNKNOWN
    }

    private const val FILES_DIR = "files"
    private const val NO_BACKUP_DIR = "no_backup"
    private const val UNKNOWN = "unknown"
}
