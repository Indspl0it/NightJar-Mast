package dev.nightjar.mast.store.control.journal

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.store.JournalStore

/** Binds the enforcement journal to the encrypted store. */
@Module
@InstallIn(SingletonComponent::class)
abstract class JournalStoreModule {
    @Binds
    abstract fun journalStore(store: RoomJournalStore): JournalStore
}
