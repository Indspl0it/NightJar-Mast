package dev.nightjar.mast.recorder.sampler.neighbour

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.recorder.runtime.RecorderComponent

/** Adds the neighbour sampler to the recorder components. The app binds the writer. */
@Module
@InstallIn(SingletonComponent::class)
abstract class NeighbourSamplerModule {
    @Binds
    @IntoSet
    abstract fun neighbourSampler(sampler: NeighbourSampler): RecorderComponent
}
