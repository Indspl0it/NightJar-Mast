package dev.nightjar.mast.enforcement.runtime

import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds

/**
 * The Hilt bindings of the enforcement runtime.
 *
 * It declares the set of [PreflightCheck] bindings, so the set exists also while no module adds a
 * check. A module adds a check with `@Binds @IntoSet`. The runtime and its log have `@Inject`
 * constructors.
 *
 * The journal, the event bus and the clock come from their own modules.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class EnforcementRuntimeModule {
    /** The preflight checks that other modules add. It can be empty. */
    @Multibinds
    abstract fun preflightChecks(): Set<PreflightCheck>
}
