package dev.nightjar.mast.store.writer

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.crypto.StoreHealthSink
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Qualifier
import javax.inject.Singleton

/** Marks the dispatcher the batching writer runs its timer and commits on. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class StoreWriterDispatcher

/**
 * Wires the one batching writer of the process.
 *
 * - The writer runs in its own scope, made from the [StoreWriterDispatcher] dispatcher, and lives as
 *   long as the process. Tests build [StoreBatchingWriter] directly with a test scope.
 * - Database failures go to the [StoreHealthSink], which backs the store health.
 * - The app shell gets [StoreBatchingWriter] to call [StoreBatchingWriter.close] when the process
 *   stops recording, so queued rows reach the database.
 */
@Module
@InstallIn(SingletonComponent::class)
object StoreWriterModule {

    @Provides
    @StoreWriterDispatcher
    fun writerDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @Singleton
    fun storeBatchingWriter(
        db: NightJarDatabase,
        health: StoreHealthSink,
        @StoreWriterDispatcher dispatcher: CoroutineDispatcher,
    ): StoreBatchingWriter = StoreBatchingWriter(
        committer = RoomBatchCommitter(db),
        health = health,
        scope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineName("store-batching-writer")),
    )

    @Provides
    fun batchingWriter(writer: StoreBatchingWriter): BatchingWriter = writer
}
