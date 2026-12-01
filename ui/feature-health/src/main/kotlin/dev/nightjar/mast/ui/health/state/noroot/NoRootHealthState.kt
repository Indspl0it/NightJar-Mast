package dev.nightjar.mast.ui.health.state.noroot

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow

/**
 * Whether root is missing: true when it was refused or revoked, false when it is granted or not
 * known yet. The Monitoring screen reads it for the Root step of the access list. A missing root
 * also shows as a problem with the action "Grant root".
 */
interface HealthRootSource {
    /** Emits on each change. */
    val rootMissing: Flow<Boolean>
}

/** Declares the optional root source of the Monitoring screen. */
@Module
@InstallIn(SingletonComponent::class)
interface NoRootHealthInputs {
    @BindsOptionalOf
    fun rootSource(): HealthRootSource
}
