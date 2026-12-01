package dev.nightjar.mast.recorder.sampler.serving

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.recorder.runtime.RecorderComponent

/** Adds the serving-cell sampler to the recorder components. The app binds the writer. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ServingSamplerModule {
    @Binds
    @IntoSet
    abstract fun servingCellSampler(sampler: ServingCellSampler): RecorderComponent
}
