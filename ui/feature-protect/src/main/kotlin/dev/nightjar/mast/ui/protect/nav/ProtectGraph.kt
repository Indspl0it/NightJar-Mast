package dev.nightjar.mast.ui.protect.nav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import dev.nightjar.mast.core.api.ui.sheet
import dev.nightjar.mast.ui.protect.changelog.ChangeLogRoute
import dev.nightjar.mast.ui.protect.home.ui.ProtectRoute
import javax.inject.Inject

/**
 * The Protect graph: the Protect tab, the rules screen, the change log, the shield sheet, the lockdown sheet
 * and the restore-everything sheet.
 */
class ProtectGraph @Inject constructor() : FeatureGraph {
    override val id: String = "protect"

    override fun register(registry: DestinationRegistry) {
        registry.screen<Route.Protect> { _, navigator -> ProtectDestination(navigator) }
        registry.screen<Route.Rules> { route, navigator -> RulesDestination(route, navigator) }
        registry.sheet<Route.ShieldSheet> { route, navigator -> ShieldDestination(route, navigator) }
        registry.sheet<Route.LockdownSheet> { route, navigator -> LockdownDestination(route, navigator) }
        registry.screen<Route.ChangeLog> { _, navigator ->
            ChangeLogRoute(
                onBack = navigator::back,
                onRestoreEverything = { navigator.navigate(Route.RestoreSheet) },
            )
        }
        registry.sheet<Route.RestoreSheet> { _, navigator -> RestoreDestination(onClose = navigator::back) }
    }
}

@Composable
private fun ProtectDestination(navigator: FeatureNavigator) {
    var restoreOpen by rememberSaveable { mutableStateOf(false) }
    ProtectRoute(navigate = navigator::navigate, onRestoreEverything = { restoreOpen = true })
    if (restoreOpen) {
        RestoreDestination(onClose = { restoreOpen = false })
    }
}

/** Adds the Protect graph to the shell. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ProtectGraphModule {
    @Binds
    @IntoSet
    abstract fun protectGraph(graph: ProtectGraph): FeatureGraph
}
