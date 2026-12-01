package dev.nightjar.mast.store.wipe

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.db.StoreHealthMonitor
import dev.nightjar.mast.store.export.bundle.ExportFiles
import dev.nightjar.mast.store.lock.AppLockManager
import dev.nightjar.mast.store.lock.SensitiveOperation
import dev.nightjar.mast.store.retention.RetentionHolds
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.util.Optional
import javax.inject.Singleton

/**
 * Provides the secure wiper.
 *
 * - The bridge ring clear is an optional binding: the bridge client binds [BridgeRingClearer] when
 *   it is in the build. Without it, the full history wipe reports that the ring was not cleared.
 * - Every wipe asks the app lock for a fresh authentication.
 * - "Remove all" empties the app data folder (except the native library link), the
 *   device-protected app data folder and the app folders on shared storage.
 * - "Start fresh" runs only while the store health reports a lost store key.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class WipeModule {
    @BindsOptionalOf
    abstract fun bridgeRingClearer(): BridgeRingClearer

    companion object {
        @Provides
        @Singleton
        fun secureWiper(
            @ApplicationContext context: Context,
            db: NightJarDatabase,
            exports: ExportFiles,
            holds: RetentionHolds,
            lock: AppLockManager,
            ring: Optional<BridgeRingClearer>,
            health: StoreHealthMonitor,
        ): SecureWiper = SecureWiper(
            database = { db.openHelper.writableDatabase },
            slicesDir = File(context.filesDir, SLICES_DIR),
            exports = exports,
            holds = holds,
            authorizer = { lock.requireFreshAuth(SensitiveOperation.WIPE) },
            ring = ring.orElse(null),
            keys = KeystoreKeyShredder(
                secretsDir = context.noBackupFilesDir,
                deviceSecretsDir = context.createDeviceProtectedStorageContext().noBackupFilesDir,
            ),
            storage = appStorage(context) { db.close() },
            clock = { System.currentTimeMillis() },
            dispatcher = Dispatchers.IO,
            // The deletes run on the open helper, so Room is told to check its observed tables.
            afterChange = { db.invalidationTracker.refreshVersionsAsync() },
            keyLost = { health.storeKeyLost.value },
        )

        /** The folder of the capture files. It is the same folder that the retention executor uses. */
        private const val SLICES_DIR = "slices"

        /** The marker of an interrupted "Remove all", in the folder that is never backed up. */
        private const val REMOVE_ALL_MARKER = "wipe-all.pending"

        /** The native library link in the app data folder. The system owns it. */
        private const val NATIVE_LIBRARY_LINK = "lib"

        private fun appStorage(context: Context, closeDatabase: () -> Unit): AppStorage {
            val roots = buildList {
                add(context.dataDir)
                // The identifier salt lives in device-protected storage.
                add(context.createDeviceProtectedStorageContext().dataDir)
                addAll(context.getExternalFilesDirs(null).filterNotNull())
                addAll(context.externalCacheDirs.filterNotNull())
            }.distinct()
            return AppStorage(
                roots = roots,
                keepNames = setOf(NATIVE_LIBRARY_LINK),
                marker = File(context.noBackupFilesDir, REMOVE_ALL_MARKER),
                closeDatabase = closeDatabase,
            )
        }
    }
}
