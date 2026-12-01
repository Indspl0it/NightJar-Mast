package dev.nightjar.mast.app.wiring.health

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.store.crypto.DatabaseKeyStorageLevelReader
import dev.nightjar.mast.store.crypto.KeyStorageLevelReader
import dev.nightjar.mast.ui.health.vm.DatabaseKeyLevelSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import javax.inject.Singleton

/**
 * Tells the Health screen whether the database key of NightJar is kept in software, from the
 * security level that the Keystore reports for NightJar's own key alias. The read never makes,
 * changes or lists keys.
 */
@Module
@InstallIn(SingletonComponent::class)
object DatabaseKeyLevelWiringModule {

    @Provides
    @Singleton
    fun keyStorageLevelReader(): KeyStorageLevelReader = DatabaseKeyStorageLevelReader()

    @Provides
    @Singleton
    fun databaseKeyLevelSource(
        reader: KeyStorageLevelReader,
        @IoDispatcher io: CoroutineDispatcher,
    ): DatabaseKeyLevelSource = keyLevelSourceOver(reader, io)
}

/** The source over [reader]. The Keystore read runs on [io], once, when the screen first collects. */
internal fun keyLevelSourceOver(reader: KeyStorageLevelReader, io: CoroutineDispatcher): DatabaseKeyLevelSource =
    DatabaseKeyLevelSource {
        flow { emit(reader.read().inSoftware) }.flowOn(io)
    }
