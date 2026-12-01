package dev.nightjar.mast.app.wiring.places

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.policy.triggers.place.AndroidPlaceLocationSource
import dev.nightjar.mast.policy.triggers.place.AndroidPlacePermission
import dev.nightjar.mast.policy.triggers.place.FilePlaceStore
import dev.nightjar.mast.ui.protect.rules.places.CityPlaceWriter
import dev.nightjar.mast.ui.protect.rules.places.PlaceRulesPort
import java.io.File
import kotlinx.coroutines.Dispatchers
import javax.inject.Singleton

/**
 * Binds the places rules screen to the place store of the place trigger, with the satellite
 * location source and the location permission check that the trigger uses too.
 */
@Module
@InstallIn(SingletonComponent::class)
object PlaceRulesWiringModule {
    @Provides
    @Singleton
    fun placeRulesPort(@ApplicationContext context: Context, store: FilePlaceStore): PlaceRulesPort =
        StorePlaceRulesPort(
            store = store,
            location = AndroidPlaceLocationSource(context),
            permission = AndroidPlacePermission(context),
        )

    @Provides
    @Singleton
    fun cityBoundarySource(@ApplicationContext context: Context): CityBoundarySource =
        FileCityBoundarySource(File(context.filesDir, "map/boundaries"), Dispatchers.IO)

    @Provides
    @Singleton
    fun cityPlaceWriter(store: FilePlaceStore, boundaries: CityBoundarySource): CityPlaceWriter =
        StoreCityPlaceWriter(store, boundaries)
}
