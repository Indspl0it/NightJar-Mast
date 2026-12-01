package dev.nightjar.mast.ui.onboarding.root

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** The recorder start binding may not exist in this build yet. The app binds it. */
@Module
@InstallIn(SingletonComponent::class)
interface RootGrantModule {
    @BindsOptionalOf
    fun recorderStartRequest(): RecorderStartRequest
}
