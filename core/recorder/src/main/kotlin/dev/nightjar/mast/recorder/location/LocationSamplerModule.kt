package dev.nightjar.mast.recorder.location

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import javax.inject.Singleton

/**
 * Adds the location sampler to the recorder components and binds its platform parts. The app
 * binds the writer.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class LocationSamplerModule {
    @Binds
    @IntoSet
    abstract fun locationSampler(sampler: LocationSampler): RecorderComponent

    companion object {
        @Provides
        @Singleton
        fun satelliteLocationSource(@ApplicationContext context: Context): SatelliteLocationSource =
            AndroidSatelliteLocationSource(context)

        @Provides
        @Singleton
        fun locationPermission(@ApplicationContext context: Context): LocationPermission =
            AndroidLocationPermission(context)
    }
}
