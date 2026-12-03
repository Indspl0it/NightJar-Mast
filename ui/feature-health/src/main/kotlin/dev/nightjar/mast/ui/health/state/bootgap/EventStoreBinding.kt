package dev.nightjar.mast.ui.health.state.bootgap

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.store.EventStore

/** Declares the optional event store. Screens that read events inject `Optional<EventStore>`. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class EventStoreOptionalModule {
    @BindsOptionalOf
    abstract fun eventStore(): EventStore
}
