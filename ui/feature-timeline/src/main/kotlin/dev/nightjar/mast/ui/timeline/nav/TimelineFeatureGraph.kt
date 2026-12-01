package dev.nightjar.mast.ui.timeline.nav

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.screen
import dev.nightjar.mast.ui.timeline.day.ui.TimelineRoute
import javax.inject.Inject

/** The timeline tab destination. The 7-day summary is the 7-day range of this screen. */
class TimelineFeatureGraph @Inject constructor() : FeatureGraph {
    override val id: String = "timeline"

    override fun register(registry: DestinationRegistry) {
        registry.screen<Route.Timeline> { route, navigator -> TimelineRoute(route, navigator) }
    }
}

/** Adds the timeline graph to the app navigation. */
@Module
@InstallIn(SingletonComponent::class)
abstract class TimelineGraphModule {
    @Binds
    @IntoSet
    abstract fun timelineGraph(graph: TimelineFeatureGraph): FeatureGraph
}
