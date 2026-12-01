package dev.nightjar.mast.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import dev.nightjar.mast.app.nav.ShellDestinations
import dev.nightjar.mast.core.api.ui.FeatureGraph
import javax.inject.Singleton

/**
 * Collects the feature graphs.
 *
 * Each feature module adds its graph with a Hilt `@IntoSet` binding of [FeatureGraph]. The shell
 * has no list of features. An empty set is valid: the shell then shows an empty surface.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class NavigationModule {

    @Multibinds
    abstract fun featureGraphs(): Set<FeatureGraph>

    companion object {
        @Provides
        @Singleton
        fun shellDestinations(graphs: Set<@JvmSuppressWildcards FeatureGraph>): ShellDestinations =
            ShellDestinations.build(graphs)
    }
}
