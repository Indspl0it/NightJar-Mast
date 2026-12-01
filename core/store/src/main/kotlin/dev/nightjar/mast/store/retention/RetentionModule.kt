package dev.nightjar.mast.store.retention

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import dev.nightjar.mast.store.api.RetentionRule
import dev.nightjar.mast.store.db.NightJarDatabase
import java.io.File
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers

/**
 * Provides the retention executor and the holds.
 *
 * - The set of [RetentionRule] is declared here, so it can be empty until modules contribute rules
 *   with `@IntoSet`.
 * - The total cap measures the whole app data folder.
 * - Capture files live under `filesDir/slices/`.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RetentionModule {

    @Multibinds
    abstract fun retentionRules(): Set<RetentionRule>

    companion object {

        @Provides
        @Singleton
        fun retentionHolds(): RetentionHolds = RetentionHolds()

        @Provides
        @Singleton
        fun retentionExecutor(
            @ApplicationContext context: Context,
            db: NightJarDatabase,
            holds: RetentionHolds,
        ): RetentionExecutor = RetentionExecutor(
            database = { db.openHelper.writableDatabase },
            slicesDir = File(context.filesDir, SLICES_DIR),
            clock = SystemRetentionClock,
            holds = holds,
            budget = DirectoryStorageBudget(listOf(context.dataDir)),
            dispatcher = Dispatchers.IO,
            // The deletes run on the open helper, so Room is told to check its observed tables.
            afterBatch = { db.invalidationTracker.refreshVersionsAsync() },
        )

        private const val SLICES_DIR = "slices"
    }
}
