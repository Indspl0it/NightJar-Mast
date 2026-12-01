package dev.nightjar.mast.enforcement.journal

import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import dev.nightjar.mast.core.api.action.ActionPlugin

/**
 * Declares the set of action plug-ins, so that the start-up resolver also builds when no action
 * is bound yet. Each action module adds its plug-in with `@Binds @IntoSet`.
 *
 * The journal store itself is bound by the store module; this module does not bind it.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class JournalModule {
    @Multibinds
    abstract fun actionPlugins(): Set<ActionPlugin>
}
