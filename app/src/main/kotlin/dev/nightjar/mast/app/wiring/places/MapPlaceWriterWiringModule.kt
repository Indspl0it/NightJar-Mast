package dev.nightjar.mast.app.wiring.places

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.policy.triggers.place.FilePlaceStore
import dev.nightjar.mast.ui.map.vm.MapPlaceWriter
import javax.inject.Singleton

/** Binds the map screen's "add a place at a point" to the place store of the place trigger. */
@Module
@InstallIn(SingletonComponent::class)
object MapPlaceWriterWiringModule {
    @Provides
    @Singleton
    fun mapPlaceWriter(store: FilePlaceStore): MapPlaceWriter = StoreMapPlaceWriter(store)
}
