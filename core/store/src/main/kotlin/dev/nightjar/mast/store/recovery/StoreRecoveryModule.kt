package dev.nightjar.mast.store.recovery

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.crypto.StoreHealthSink
import dev.nightjar.mast.store.crypto.StoreSecrets
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.db.StoreHealthMonitor
import kotlinx.coroutines.Dispatchers
import java.util.Optional
import javax.inject.Singleton

/**
 * Provides database recovery.
 *
 * The app binds [RingReplay] over the bridge and [RescoreRequest] over the correlator. Without
 * them, recovery still salvages and rebuilds the database, and the monitoring gap covers the whole
 * lost history. The app starts [StoreRecoveryWatcher] once at start.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class StoreRecoveryModule {

    @BindsOptionalOf
    abstract fun ringReplay(): RingReplay

    @BindsOptionalOf
    abstract fun rescoreRequest(): RescoreRequest

    companion object {

        @Provides
        @Singleton
        fun storeRecovery(
            @ApplicationContext context: Context,
            db: NightJarDatabase,
            secrets: StoreSecrets,
            writer: BatchingWriter,
            health: StoreHealthSink,
            replay: Optional<RingReplay>,
            rescore: Optional<RescoreRequest>,
        ): StoreRecovery = StoreRecovery(
            host = RoomRecoveryHost(db, context),
            opener = SqlCipherSalvageOpener(secrets.databaseKey),
            writer = writer,
            health = health,
            replay = replay.orElse(null),
            rescore = rescore.orElse(null),
            dispatcher = Dispatchers.IO,
        )

        @Provides
        @Singleton
        fun storeRecoveryWatcher(monitor: StoreHealthMonitor, recovery: StoreRecovery): StoreRecoveryWatcher =
            StoreRecoveryWatcher(monitor, recovery)
    }
}
