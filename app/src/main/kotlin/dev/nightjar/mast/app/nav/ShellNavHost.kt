package dev.nightjar.mast.app.nav

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.navigation
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import dev.nightjar.mast.BuildConfig
import dev.nightjar.mast.app.deeplink.DeepLinkNotice
import dev.nightjar.mast.app.deeplink.DeepLinkPlan
import dev.nightjar.mast.app.shell.ShellFrame
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.SheetRoute
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.store.lock.LockState
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.reflect.KClass
import kotlinx.coroutines.flow.first

/**
 * The root of the app shell: the app lock gate, the navigation host and the sheet layer.
 *
 * The navigation controller and the open sheet are held here, above the lock gate. They save
 * their state, so the back stack and an open sheet survive a configuration change, process death
 * and a relock.
 *
 * @param pendingDeepLink The plan of a deep-link entry, or null. The shell opens its back stack
 *   and sheet once the content shows, shows its note, and then calls [onDeepLinkConsumed].
 * @param credentialSetup Whether the phone has a credential that can unlock the app.
 * @param onUnlock Asks the user to authenticate.
 * @param onOpenSecuritySettings Opens the settings screen that sets up a credential.
 * @param onExit Leaves the app. The shell calls it for back on the first destination.
 */
@Composable
internal fun ShellRoot(
    destinations: ShellDestinations,
    lockState: LockState,
    credentialSetup: CredentialSetup,
    pendingDeepLink: DeepLinkPlan?,
    onDeepLinkConsumed: () -> Unit,
    onUnlock: () -> Unit,
    onOpenSecuritySettings: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val navController = rememberNavController()
    val openSheet = rememberSaveable(stateSaver = SheetRouteSaver) { mutableStateOf<SheetRoute?>(null) }
    ShellLockGate(
        lockState = lockState,
        credentialSetup = credentialSetup,
        onUnlock = onUnlock,
        onOpenSecuritySettings = onOpenSecuritySettings,
        modifier = modifier,
    ) {
        ShellNavHost(
            destinations = destinations,
            navController = navController,
            openSheet = openSheet,
            pendingDeepLink = pendingDeepLink,
            onDeepLinkConsumed = onDeepLinkConsumed,
            onExit = onExit,
        )
    }
}

/**
 * One navigation host with every registered destination, and the open sheet drawn over it.
 *
 * The start destination comes from [startDestinationFor]. When no graph supplies a usable start,
 * the host shows an empty themed surface.
 */
@Composable
internal fun ShellNavHost(
    destinations: ShellDestinations,
    navController: NavHostController,
    openSheet: MutableState<SheetRoute?>,
    pendingDeepLink: DeepLinkPlan?,
    onDeepLinkConsumed: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val start = remember(destinations) { startDestinationFor(destinations) }
    if (start == null) {
        Box(modifier = modifier.fillMaxSize().background(NjMastTheme.colors.bg))
        return
    }
    val currentOnExit by rememberUpdatedState(onExit)
    val currentOnDeepLinkConsumed by rememberUpdatedState(onDeepLinkConsumed)
    val notice = rememberSaveable { mutableStateOf<DeepLinkNotice?>(null) }
    val navigator = remember(destinations, navController, openSheet) {
        ShellNavigator(destinations, navController, openSheet) { currentOnExit() }
    }
    // Only the debug walkthrough posts route requests. A release build never collects them.
    if (BuildConfig.DEBUG) RouteRequestEffect(navigator)
    Box(modifier = modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        ShellFrame(
            navController = navController,
            deepLinkNotice = notice.value,
            onDeepLinkNoticeShown = { notice.value = null },
            onOpenMonitoring = { navigator.navigate(Route.Monitoring) },
        ) {
            NavHost(
                navController = navController,
                startDestination = start,
                modifier = Modifier.fillMaxSize(),
            ) {
                destinations.screens.forEach { it.addTo(this, navigator) }
                destinations.research?.let { research ->
                    navigation(startDestination = research.startDestination, route = Route.Research::class) {
                        research.screens.forEach { it.addTo(this, navigator) }
                    }
                }
            }
        }
        SheetLayer(destinations = destinations, openSheet = openSheet, navigator = navigator)
    }
    LaunchedEffect(pendingDeepLink) {
        if (pendingDeepLink != null) {
            // The frame composes the graph in a later pass, so wait for the first entry of the start
            // destination. This is an event, not a timer.
            navController.currentBackStackEntryFlow.first()
            navigator.openPlan(pendingDeepLink.backStack, pendingDeepLink.sheet)
            pendingDeepLink.notice?.let { notice.value = it }
            currentOnDeepLinkConsumed()
        }
    }
}

/**
 * Opens the route that the debug walkthrough posts in [RouteRequests], through [navigator], so the
 * same planner rules apply as for a tap. The request is cleared once it is open.
 */
@Composable
private fun RouteRequestEffect(navigator: ShellNavigator) {
    val routeRequest by RouteRequests.requests.collectAsStateWithLifecycle()
    LaunchedEffect(routeRequest) {
        when (val request = routeRequest) {
            is Route -> navigator.navigate(request)
            is ResearchRoute -> navigator.navigate(request)
            else -> return@LaunchedEffect
        }
        routeRequest?.let { RouteRequests.consumed(it) }
    }
}

/**
 * Draws the open sheet over the current destination. A sheet never goes on the back stack. The
 * system back gesture closes it. A restored sheet whose graph is gone is cleared.
 */
@Composable
private fun SheetLayer(
    destinations: ShellDestinations,
    openSheet: MutableState<SheetRoute?>,
    navigator: FeatureNavigator,
) {
    val sheet = openSheet.value ?: return
    val entry = destinations.sheetFor(sheet)
    if (entry == null) {
        LaunchedEffect(sheet) {
            if (openSheet.value == sheet) openSheet.value = null
        }
        return
    }
    BackHandler { navigator.back() }
    // Each opening gets its own view model store, so a closed sheet leaves no state behind.
    key(sheet) { SheetViewModelScope { entry.Render(sheet, navigator) } }
}

/**
 * Decodes the route of [entry] and shows [content]. A route that does not decode (for example
 * saved state from an older app version) shows nothing, and the shell goes back one step.
 */
@Composable
internal fun <T : Any> DecodedDestination(
    entry: NavBackStackEntry,
    route: KClass<T>,
    navigator: FeatureNavigator,
    content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
) {
    val value = remember(entry) { decodeRoute(entry, route) }
    if (value == null) {
        LaunchedEffect(entry) { navigator.back() }
    } else {
        content(value, navigator)
    }
}

private fun <T : Any> decodeRoute(entry: NavBackStackEntry, route: KClass<T>): T? = try {
    entry.toRoute<T>(route)
} catch (ignored: IllegalArgumentException) {
    null
} catch (ignored: IllegalStateException) {
    null
}
