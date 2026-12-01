package dev.nightjar.mast.ui.status.nav

import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.screen
import dev.nightjar.mast.core.api.ui.sheet
import dev.nightjar.mast.ui.status.check.ui.CheckScreen
import dev.nightjar.mast.ui.status.check.ui.MuteSheetRoute
import dev.nightjar.mast.ui.status.radio.ui.RadioScreen
import dev.nightjar.mast.ui.status.ui.StatusScreen

/**
 * The Status, SIM detail, Check and mute sheet destinations. Status is the shell's start destination. The first-run onboarding
 * shows inside it through the Status content slot.
 */
class StatusGraph : FeatureGraph {
    override val id: String = "status"

    override fun register(registry: DestinationRegistry) {
        registry.screen<Route.Status> { _, navigator -> StatusScreen(navigator) }
        registry.screen<Route.Radio> { route, navigator -> RadioScreen(route.simSlot, navigator) }
        registry.screen<Route.Sim> { route, navigator -> RadioScreen(route.simSlot, navigator) }
        registry.screen<Route.Check> { route, navigator -> CheckScreen(route.checkId, navigator) }
        registry.sheet<Route.MuteSheet> { route, navigator -> MuteSheetRoute(route, navigator::back) }
    }
}
