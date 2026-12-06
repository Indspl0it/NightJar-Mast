package dev.nightjar.mast.enforcement.restore

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Declares the optional pause of [RestoreEverything]. The app binds [EnforcementPause] to the
 * policy. Without it, a restore still reverts every change but is never reported as complete.
 * Also declares the optional bridge restore-all [ModemRestoreAll], the fallback when the journal
 * cannot be read.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RestoreModule {
    @BindsOptionalOf
    abstract fun enforcementPause(): EnforcementPause

    @BindsOptionalOf
    abstract fun modemRestoreAll(): ModemRestoreAll

    @BindsOptionalOf
    abstract fun appBlockRelease(): AppBlockRelease
}
