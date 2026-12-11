package dev.nightjar.mast.ui.status.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.core.api.ui.UiContribution
import dev.nightjar.mast.core.api.ui.UiContributionSlot as ContributionSlotKey
import dev.nightjar.mast.core.api.ui.UiContributionState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.component.kit.NjHeaderCard
import dev.nightjar.mast.ui.design.component.kit.NjBadgeTone
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.component.kit.NjTopBarAction
import dev.nightjar.mast.ui.design.component.verdict.HeroAction
import dev.nightjar.mast.ui.design.component.verdict.MonitoringPill
import dev.nightjar.mast.ui.design.component.verdict.VerdictHero
import dev.nightjar.mast.ui.design.icon.NjLogo
import dev.nightjar.mast.ui.design.slot.StateSlotEntry
import dev.nightjar.mast.ui.design.slot.StateSlotHost
import dev.nightjar.mast.ui.design.slot.UiContributionEntry
import dev.nightjar.mast.ui.design.slot.UiContributionSlot
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.status.R
import dev.nightjar.mast.ui.status.vm.HeroSentence
import dev.nightjar.mast.ui.status.vm.StatusUiState
import dev.nightjar.mast.ui.status.vm.StatusViewModel
import dev.nightjar.mast.ui.status.vm.WithBody
import java.time.ZoneId

/** The Status destination. The first-run onboarding replaces the content through the content slot. */
@Composable
fun StatusScreen(
    navigator: FeatureNavigator,
    modifier: Modifier = Modifier,
    viewModel: StatusViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val banner = slotEntries(viewModel.slotProviders, StateSlotKey.STATUS_BANNER)
    val content = slotEntries(viewModel.slotProviders, StateSlotKey.STATUS_CONTENT)
    when (contentSlotState(content)) {
        ContentSlot.Pending -> Box(modifier.fillMaxSize().background(NjMastTheme.colors.bg))
        ContentSlot.Shown -> Box(modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
            StateSlotHost(slot = StateSlotKey.STATUS_CONTENT.id, entries = content)
        }
        ContentSlot.None -> StatusContent(
            state = state,
            navigator = navigator,
            banner = { StateSlotHost(slot = StateSlotKey.STATUS_BANNER.id, entries = banner) },
            belowChecks = { Contributions(viewModel.contributions) },
            modifier = modifier,
        )
    }
}

/**
 * The Status content for one state: the monitoring pill, the verdict, the banners, the SIM rows, the Guard
 * row, the 9 checks, the last 7 days and the limit line.
 */
@Composable
fun StatusContent(
    state: StatusUiState,
    navigator: FeatureNavigator,
    modifier: Modifier = Modifier,
    banner: @Composable () -> Unit = {},
    belowChecks: @Composable () -> Unit = {},
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val colors = NjMastTheme.colors
    val spacing = NjMastTheme.spacing
    val body = (state as? WithBody)?.body
    val pill = monitoring(body?.monitoring ?: (state as? StatusUiState.Unavailable)?.health?.monitoring)
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        NjTopBar(
            title = stringResource(R.string.status_title),
            brandMark = { NjLogo() },
            trailing = { MonitoringPill(monitoring = pill, onClick = { navigator.navigate(Route.Monitoring) }) },
            actions = listOf(
                NjTopBarAction("settings", stringResource(R.string.status_settings)) {
                    navigator.navigate(Route.Settings)
                },
            ),
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier
                    .widthIn(max = CONTENT_MAX_WIDTH)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = spacing.screenSide, vertical = spacing.s),
                verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
            ) {
                Hero(state, navigator, zone)
                banner()
                if (body != null) {
                    StatusSims(body, navigator)
                    StatusGuard(body, navigator)
                    StatusChecks(body, navigator)
                    belowChecks()
                    StatusWeek(body, navigator, zone)
                }
            }
        }
    }
}

@Composable
private fun Hero(state: StatusUiState, navigator: FeatureNavigator, zone: ZoneId) {
    val sentence = heroSentenceText(state, zone)
    val hero = heroState(state)
    if (hero == null) {
        NjHeaderCard(
            title = stringResource(R.string.status_hero_no_sim_title),
            icon = "sim_card",
            tone = NjBadgeTone.Neutral,
            subLines = listOf(sentence),
        )
        return
    }
    val route = heroAction(state)
    val partial = (state as? StatusUiState.Clear)?.body?.sentence as? HeroSentence.Partial
    val fix = partial != null
    // A failing part with a known name: the part is the title, the cause is the line, and a meter of
    // the monitoring parts sits under it, so the card says what fails, since when, and how much.
    val cause = partial?.cause?.takeIf { it.part != null }
    VerdictHero(
        state = hero,
        sentence = cause?.let { partCauseText(it, zone) } ?: sentence,
        title = cause?.part?.let { stringResource(it.heroTitleRes()) },
        below = cause?.let { { PartMeter(failing = it.failing) } },
        action = route?.let { target ->
            HeroAction(
                label = stringResource(if (fix) R.string.status_hero_fix else R.string.status_hero_open),
                onClick = { navigator.navigate(target) },
            )
        },
    )
}

@Composable
private fun Contributions(contributions: List<UiContribution>) {
    if (contributions.isEmpty()) return
    val slot = ContributionSlotKey.STATUS_BELOW_CHECKS
    val entries = contributions.filter { it.slot == slot }.map { contribution ->
        UiContributionEntry(
            id = contribution.meta.id,
            slot = slot.id,
            order = contribution.order,
            available = true,
        ) { contribution.Content(UiContributionState(slot, SimSlot.DEVICE, emptySet())) }
    }
    UiContributionSlot(slotId = slot.id, contributions = entries)
}

private enum class ContentSlot { None, Pending, Shown }

@Composable
private fun slotEntries(providers: List<StateSlotProvider>, key: StateSlotKey): List<StateSlotEntry> =
    providers.filter { it.slot == key }.map { provider ->
        val visible by provider.visible.collectAsStateWithLifecycle(initialValue = null)
        StateSlotEntry(provider.id, key.id, provider.priority, visible) { provider.Content() }
    }

private fun contentSlotState(entries: List<StateSlotEntry>): ContentSlot {
    for (entry in entries.sortedWith(compareByDescending<StateSlotEntry> { it.priority }.thenBy { it.id })) {
        when (entry.visible) {
            true -> return ContentSlot.Shown
            null -> return ContentSlot.Pending
            false -> continue
        }
    }
    return ContentSlot.None
}

private val CONTENT_MAX_WIDTH = 640.dp
