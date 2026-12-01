package dev.nightjar.mast.store.size

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Binds the recorder table size and trim service to the encrypted store. */
@Module
@InstallIn(SingletonComponent::class)
abstract class StoreSizesModule {
    @Binds
    abstract fun storeSizes(sizes: RoomStoreSizes): StoreSizes
}
