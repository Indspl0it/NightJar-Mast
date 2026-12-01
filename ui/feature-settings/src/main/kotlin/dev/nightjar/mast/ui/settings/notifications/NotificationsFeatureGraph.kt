package dev.nightjar.mast.ui.settings.notifications

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.screen
import javax.inject.Inject

/** The Notifications screen in the shell's navigation graph. */
class NotificationsFeatureGraph @Inject constructor() : FeatureGraph {
    override val id: String = ID

    override fun register(registry: DestinationRegistry) {
        registry.screen<Route.Notifications> { _, navigator ->
            NotificationsRoute(onBack = navigator::back)
        }
    }

    companion object {
        const val ID: String = "settings-notifications"
    }
}

/**
 * The Notifications screen. The muted-analyzer source comes from the alert module; until a
 * module binds it, the list says "Not available yet".
 */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class NotificationsModule {
    @Binds
    @IntoSet
    abstract fun graph(graph: NotificationsFeatureGraph): FeatureGraph

    @Binds
    abstract fun preferences(store: SharedNotificationPreferences): NotificationPreferences

    @BindsOptionalOf
    abstract fun mutedAnalyzers(): MutedAnalyzerSource

    /** The store of the switches that the alert pipeline reads. The app binds it. */
    @BindsOptionalOf
    abstract fun alertNotificationStore(): AlertNotificationStore

    /** The two alerts about NightJar itself. The app binds it; without it the two switches are hidden. */
    @BindsOptionalOf
    abstract fun selfAlertSwitches(): SelfAlertSwitches
}
