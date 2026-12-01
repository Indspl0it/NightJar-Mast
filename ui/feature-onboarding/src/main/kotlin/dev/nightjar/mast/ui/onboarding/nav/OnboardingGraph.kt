package dev.nightjar.mast.ui.onboarding.nav

import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.screen
import dev.nightjar.mast.ui.onboarding.guide.GuideRoute
import dev.nightjar.mast.ui.onboarding.howitworks.HowItWorksFlow
import dev.nightjar.mast.ui.onboarding.howitworks.HowItWorksPage

/**
 * The onboarding destinations: Welcome, Device check and Level, and the Guide pages.
 *
 * After the first run these routes open "How NightJar works", the read-only replay. Each one hosts
 * the page flow from its own page, so the back stack holds one entry for the whole flow, and
 * finishing or leaving the flow goes back once. The first run does not use these routes: it runs
 * inside the Status destination through [OnboardingGateSlot], so Status is the only back stack
 * entry after onboarding.
 */
class OnboardingGraph : FeatureGraph {
    override val id: String = "onboarding"

    override fun register(registry: DestinationRegistry) {
        registry.screen<Route.Welcome> { _, navigator -> HowItWorksFlow(HowItWorksPage.WELCOME, navigator) }
        registry.screen<Route.DeviceCheck> { _, navigator -> HowItWorksFlow(HowItWorksPage.DEVICE_CHECK, navigator) }
        registry.screen<Route.ChooseLevel> { _, navigator -> HowItWorksFlow(HowItWorksPage.LEVEL, navigator) }
        registry.screen<Route.Guide> { route, navigator -> GuideRoute(route.page, navigator) }
    }
}
