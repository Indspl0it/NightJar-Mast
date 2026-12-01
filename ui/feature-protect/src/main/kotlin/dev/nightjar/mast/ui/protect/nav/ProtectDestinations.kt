package dev.nightjar.mast.ui.protect.nav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveable
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.protect.lockdown.LockdownSheetRoute
import dev.nightjar.mast.ui.protect.restore.RestoreEverythingEntry
import dev.nightjar.mast.ui.protect.rules.RulesSections
import dev.nightjar.mast.ui.protect.rules.attack.AttackRulesRoute
import dev.nightjar.mast.ui.protect.rules.modem.ModemRulesRoute
import dev.nightjar.mast.ui.protect.rules.places.PlacesRulesRoute
import dev.nightjar.mast.ui.protect.rules.schedule.ScheduleRulesRoute
import dev.nightjar.mast.ui.protect.rules.untrusted.UntrustedCellsRoute
import dev.nightjar.mast.ui.protect.rules.wifi.WifiRulesRoute
import dev.nightjar.mast.ui.protect.shield.ShieldHome
import dev.nightjar.mast.ui.protect.shield.ShieldOrigin
import dev.nightjar.mast.ui.protect.shield.ShieldSheetRoute

/** The rules screen. */
@Composable
internal fun RulesDestination(route: Route.Rules, navigator: FeatureNavigator) {
    // An unknown section opens the places rules.
    when (route.section) {
        Route.Rules.SECTION_MODEM -> ModemRulesRoute(navigate = navigator::navigate, onBack = navigator::back)
        RulesSections.SCHEDULE -> ScheduleRulesRoute(onBack = navigator::back)
        RulesSections.WIFI -> WifiRulesRoute(onBack = navigator::back)
        RulesSections.ATTACK -> AttackRulesRoute(
            onBack = navigator::back,
            onOpenLockdown = { navigator.navigate(Route.LockdownSheet()) },
        )
        Route.Rules.SECTION_UNTRUSTED -> UntrustedCellsRoute(onBack = navigator::back)
        else -> PlacesRulesRoute(onBack = navigator::back, onPickOnMap = { navigator.navigate(Route.Map(pickPlace = true)) })
    }
}

/** The shield sheet. */
@Composable
internal fun ShieldDestination(route: Route.ShieldSheet, navigator: FeatureNavigator) {
    // Taken once, kept over a rotation: the rules screen that opened this sheet hides its own link.
    val origin = rememberSaveable { ShieldOrigin.take()?.name.orEmpty() }.ifEmpty { null }
    ShieldSheetRoute(
        route = route,
        onClose = navigator::back,
        hiddenHome = origin?.let { name -> ShieldHome.entries.firstOrNull { it.name == name } },
        onOpenHome = { home ->
            // The sheet closes, then the rules screen of the feature opens.
            navigator.back()
            navigator.navigate(Route.Rules(home.section))
        },
        onOpenFeature = { featureId ->
            // The log shows a value that another feature's sheet controls: swap this sheet for that one.
            navigator.back()
            navigator.navigate(Route.ShieldSheet(featureId))
        },
        onOpenChangeLog = {
            navigator.back()
            navigator.navigate(Route.ChangeLog)
        },
        onOpenCheck = { checkId ->
            // The sheet closes, then the check family that watches this shield opens.
            navigator.back()
            navigator.navigate(Route.Check(checkId))
        },
    )
}

/** The lockdown sheet. */
@Composable
internal fun LockdownDestination(route: Route.LockdownSheet, navigator: FeatureNavigator) {
    LockdownSheetRoute(route = route, onClose = navigator::back)
}

/** The restore-everything flow, over the Protect screen. */
@Composable
internal fun RestoreDestination(onClose: () -> Unit) {
    RestoreEverythingEntry(onClose = onClose)
}
