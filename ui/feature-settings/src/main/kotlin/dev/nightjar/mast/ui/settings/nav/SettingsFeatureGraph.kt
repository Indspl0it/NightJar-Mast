package dev.nightjar.mast.ui.settings.nav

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
import dev.nightjar.mast.ui.settings.home.SettingsNavigation
import dev.nightjar.mast.ui.settings.home.SettingsRoute
import javax.inject.Inject

/** The Settings screen in the shell's navigation graph. */
class SettingsFeatureGraph @Inject constructor() : FeatureGraph {
    override val id: String = ID

    override fun register(registry: DestinationRegistry) {
        registry.screen<Route.Settings> { _, navigator ->
            SettingsRoute(navigation = settingsNavigation(navigator))
        }
    }

    companion object {
        const val ID: String = "settings"

        /** Each row of the Settings screen goes to a route of the shell. */
        fun settingsNavigation(navigator: FeatureNavigator): SettingsNavigation = SettingsNavigation(
            onBack = navigator::back,
            onNotifications = { navigator.navigate(Route.Notifications) },
            onExport = { navigator.navigate(Route.ExportSheet(incidentId = null)) },
            onHealth = { navigator.navigate(Route.Health) },
            onResearch = { navigator.navigate(Route.Research) },
            onHowItWorks = { navigator.navigate(Route.Welcome) },
            onLegend = { navigator.navigate(Route.Guide(Route.Guide.PAGE_LEGEND)) },
            onCannotSee = { navigator.navigate(Route.Guide(Route.Guide.PAGE_LIMITS)) },
        )
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class SettingsGraphModule {
    @Binds
    @IntoSet
    abstract fun settingsGraph(graph: SettingsFeatureGraph): FeatureGraph
}
