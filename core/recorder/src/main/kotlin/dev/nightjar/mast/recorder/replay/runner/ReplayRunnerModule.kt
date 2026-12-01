package dev.nightjar.mast.recorder.replay.runner

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Declares the replay ports as optional, so the app graph is complete also before the app binds
 * them. The app binds [ReplayPipeline] to the replay harness, [ReplayRunStore] to the store and
 * [ReplayForegroundNotice] to its notification.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ReplayRunnerModule {
    @BindsOptionalOf
    abstract fun replayPipeline(): ReplayPipeline

    @BindsOptionalOf
    abstract fun replayRunStore(): ReplayRunStore

    @BindsOptionalOf
    abstract fun replayForegroundNotice(): ReplayForegroundNotice
}
