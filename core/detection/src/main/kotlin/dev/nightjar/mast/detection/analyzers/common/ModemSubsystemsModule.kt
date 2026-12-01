package dev.nightjar.mast.detection.analyzers.common

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Declares the modem subsystem names as optional, so the crash analyzers inject them as
 * `Optional<ModemSubsystems>`. The app binds them from the selected device profile. Until then no
 * restart is taken as a modem restart.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ModemSubsystemsModule {
    @BindsOptionalOf
    abstract fun optionalModemSubsystems(): ModemSubsystems
}
