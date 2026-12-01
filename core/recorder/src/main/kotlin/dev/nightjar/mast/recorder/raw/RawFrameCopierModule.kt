package dev.nightjar.mast.recorder.raw

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.recorder.runtime.RecorderComponent

/**
 * Adds the raw frame copier to the recorder components. The app binds [RawFrameBridge] and
 * [RawFrameStore]; until it binds both, the copier has nothing to copy and stops at once.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RawFrameCopierModule {
    @BindsOptionalOf
    abstract fun rawFrameBridge(): RawFrameBridge

    @BindsOptionalOf
    abstract fun rawFrameStore(): RawFrameStore

    @BindsOptionalOf
    abstract fun rawCopyTriggers(): RawCopyTriggers

    @Binds
    @IntoSet
    abstract fun rawFrameCopier(copier: RawFrameCopier): RecorderComponent
}
