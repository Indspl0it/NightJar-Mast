package dev.nightjar.mast.ui.settings.nav

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import android.content.Context
import android.content.Intent
import androidx.compose.ui.platform.LocalContext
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
            val context = LocalContext.current
            SettingsRoute(navigation = settingsNavigation(navigator, onHelpPages = { openHelpPages(context) }))
        }
    }

    companion object {
        const val ID: String = "settings"

        /** Each row of the Settings screen goes to a route of the shell. */
        fun settingsNavigation(navigator: FeatureNavigator, onHelpPages: () -> Unit = {}): SettingsNavigation = SettingsNavigation(
            onBack = navigator::back,
            onNotifications = { navigator.navigate(Route.Notifications) },
            onExport = { navigator.navigate(Route.ExportSheet(incidentId = null)) },
            onHealth = { navigator.navigate(Route.Health) },
            onResearch = { navigator.navigate(Route.Research) },
            onHowItWorks = { navigator.navigate(Route.Welcome) },
            onLegend = { navigator.navigate(Route.Guide(Route.Guide.PAGE_LEGEND)) },
            onHelpPages = onHelpPages,
            onCannotSee = { navigator.navigate(Route.Guide(Route.Guide.PAGE_LIMITS)) },
        )

        /** The class of the help viewer. It is in the app module, which this module cannot depend on. */
        private const val HELP_ACTIVITY: String = "dev.nightjar.mast.app.help.HelpActivity"

        /** Opens the help pages. The viewer is in the app; a missing viewer does nothing. */
        internal fun openHelpPages(context: Context) {
            val intent = Intent().setClassName(context.packageName, HELP_ACTIVITY)
            runCatching { context.startActivity(intent) }
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class SettingsGraphModule {
    @Binds
    @IntoSet
    abstract fun settingsGraph(graph: SettingsFeatureGraph): FeatureGraph
}
