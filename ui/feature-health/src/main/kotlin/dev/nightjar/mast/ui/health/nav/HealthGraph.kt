package dev.nightjar.mast.ui.health.nav

import androidx.compose.runtime.Composable
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.core.api.ui.screen
import dev.nightjar.mast.ui.health.ui.HealthRoute
import javax.inject.Inject

/**
 * The Monitoring graph: the Monitoring screen. Its restart list and the LSPosed guide are pages of the
 * screen, not routes. The old Health route stays registered, so an old link or saved state still opens it.
 */
class HealthGraph @Inject constructor() : FeatureGraph {
    override val id: String = "health"

    override fun register(registry: DestinationRegistry) {
        registry.screen<Route.Monitoring> { _, navigator -> HealthDestination(navigator) }
        @Suppress("DEPRECATION")
        registry.screen<Route.Health> { _, navigator -> HealthDestination(navigator) }
    }
}

@Composable
private fun HealthDestination(navigator: FeatureNavigator) {
    HealthRoute(
        navigate = navigator::navigate,
        onBack = navigator::back,
    )
}

/** Adds the Health graph to the shell. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class HealthGraphModule {
    @Binds
    @IntoSet
    abstract fun healthGraph(graph: HealthGraph): FeatureGraph
}
