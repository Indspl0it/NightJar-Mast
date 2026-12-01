package dev.nightjar.mast.enforcement.backup

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Declares the optional backup reader. The backup is an optional user action: no preflight check
 * refuses a write for a missing backup. The app binds [BackupValidityReader] to show the state.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class BackupModule {
    @BindsOptionalOf
    abstract fun validityReader(): BackupValidityReader
}
