package dev.nightjar.mast.app.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import dev.nightjar.mast.R
import dev.nightjar.mast.app.deeplink.DeepLinkNotice
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.ui.design.component.kit.NjSnackbarHost
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** The design status area: the top inset of a tab screen is at least this high. */
private val STATUS_AREA_TOP = 32.dp

/**
 * The shell around the navigation host: the bar or rail, the unread badge, the monitoring strip
 * and the snackbar host.
 *
 * The bar shows on every screen except the first run screens. A detail screen keeps the tab that it
 * opened over selected, so the user always knows which view they are in. Its model is the
 * activity's [ShellViewModel], so the caller passes only the navigation controller and the
 * content. Composition opens nothing: the badge and the strip show when the data arrives.
 *
 * @param onOpenMonitoring Opens the Monitoring screen. The strip calls it.
 */
@Composable
internal fun ShellFrame(
    navController: NavHostController,
    modifier: Modifier = Modifier,
    deepLinkNotice: DeepLinkNotice? = null,
    onDeepLinkNoticeShown: () -> Unit = {},
    onOpenMonitoring: () -> Unit = {},
    content: @Composable () -> Unit,
) {
    val model: ShellViewModel = viewModel()
    val state by model.uiState.collectAsStateWithLifecycle()
    val stackState = navController.collectShellNavState()
    // The first run shows over the Status tab. Until it ends, the screen has no bar.
    val nav = if (state.firstRunDone == false) ShellNavState.Hidden else stackState
    val snackbarHostState = remember { SnackbarHostState() }
    DeepLinkNoticeEffect(deepLinkNotice, snackbarHostState, onDeepLinkNoticeShown)
    val shown = nav as? ShellNavState.Shown
    ShellChrome(
        selectedTab = shown?.tab,
        atRoot = shown?.atRoot ?: true,
        unread = state.unread,
        monitoring = state.monitoring,
        snackbarHostState = snackbarHostState,
        onSelectTab = { navController.selectTab(it, shown?.tab, shown?.atRoot ?: false) },
        onOpenMonitoring = onOpenMonitoring,
        modifier = modifier,
        content = content,
    )
}

/** Shows the note of a deep link once, for example when its incident is deleted. */
@Composable
private fun DeepLinkNoticeEffect(notice: DeepLinkNotice?, hostState: SnackbarHostState, onShown: () -> Unit) {
    val incidentGone = stringResource(R.string.app_deep_link_incident_gone)
    val currentOnShown by rememberUpdatedState(onShown)
    LaunchedEffect(notice) {
        when (notice) {
            DeepLinkNotice.INCIDENT_GONE -> {
                // Clear after the snackbar ends: clearing first would cancel this effect.
                hostState.showSnackbar(incidentGone)
                currentOnShown()
            }
            null -> Unit
        }
    }
}

/**
 * The shell layout without a model, for tests and previews.
 *
 * A window of [RAIL_MIN_WIDTH] or more gets a rail on the start side. A narrower window gets the
 * bar at the bottom. The strip shows under the status bar of the tabs other than Status when
 * [monitoring] is known and not live.
 *
 * @param selectedTab The tab that shows, or null on a first run screen. Null hides the bar.
 * @param atRoot True on the root of the tab. False on a detail screen over the tab.
 * @param unread The unread incidents. Null (not known) and 0 show no badge.
 * @param monitoring How well NightJar sees now, or null when it is not known.
 */
@Composable
internal fun ShellChrome(
    selectedTab: ShellTab?,
    unread: Int?,
    snackbarHostState: SnackbarHostState,
    onSelectTab: (ShellTab) -> Unit,
    modifier: Modifier = Modifier,
    atRoot: Boolean = true,
    monitoring: MonitoringState? = null,
    onOpenMonitoring: () -> Unit = {},
    content: @Composable () -> Unit,
) {
    val colors = NjMastTheme.colors
    BoxWithConstraints(modifier = modifier.fillMaxSize().background(colors.bg)) {
        val rail = selectedTab != null && maxWidth >= RAIL_MIN_WIDTH
        val bar = selectedTab != null && !rail
        val strip = ShellStripKind.of(monitoring, selectedTab)
        Row(modifier = Modifier.fillMaxSize()) {
            if (rail) {
                ShellNavRail(selectedTab = selectedTab, unread = unread, onSelectTab = onSelectTab)
            }
            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                if (strip != null) {
                    ShellMonitoringStrip(
                        kind = strip,
                        onOpen = onOpenMonitoring,
                        modifier = Modifier.statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                val contentInsets = when {
                    // A first run screen fills the window: it keeps clear of every system bar.
                    selectedTab == null -> WindowInsets.safeDrawing
                    // The strip sits under the status bar already.
                    strip != null -> WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                    // Tab roots draw under the status bar from the design status area down.
                    atRoot -> WindowInsets.statusBars.union(WindowInsets(top = STATUS_AREA_TOP))
                    // A detail screen keeps clear of the status bar. The bar covers the bottom.
                    else -> WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                }.let { insets ->
                    if (!rail) {
                        insets
                    } else {
                        // The rail is a sibling, so its start inset is not consumed for the content:
                        // take it out here. No bar covers the bottom, so the content keeps clear of it.
                        insets.exclude(WindowInsets.safeDrawing.only(WindowInsetsSides.Start))
                            .union(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                    }
                }
                Box(modifier = Modifier.windowInsetsPadding(contentInsets).weight(1f).fillMaxWidth()) { content() }
                if (bar) {
                    ShellNavBar(selectedTab = selectedTab, unread = unread, onSelectTab = onSelectTab)
                }
            }
        }
        NjSnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = if (bar) NjMastTheme.sizes.navBar else 0.dp),
        )
    }
}
