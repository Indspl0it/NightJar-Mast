package dev.nightjar.mast.ui.map.tower

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.screen
import dev.nightjar.mast.ui.map.cell.CellRoute
import javax.inject.Inject

/** The tower screen destination. */
class TowerFeatureGraph @Inject constructor() : FeatureGraph {
    override val id: String = "tower"

    override fun register(registry: DestinationRegistry) {
        registry.screen<Route.Cell> { route, navigator -> CellRoute(route.cellKey, navigator) }
        registry.screen<Route.Tower> { route, navigator -> CellRoute(route.cellKey, navigator) }
    }
}

/** Adds the tower graph to the app navigation. */
@Module
@InstallIn(SingletonComponent::class)
abstract class TowerGraphModule {
    @Binds
    @IntoSet
    abstract fun towerGraph(graph: TowerFeatureGraph): FeatureGraph
}
