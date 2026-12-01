package dev.nightjar.mast.ui.onboarding.guide

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.R
import dev.nightjar.mast.ui.onboarding.howitworks.HonestLimits
import dev.nightjar.mast.ui.onboarding.howitworks.LimitGroup

/** The guide page of the LSPosed plug-in. It is not one of the fixed page ids of the route model. */
const val GUIDE_PAGE_LSPOSED: String = "lsposed"

/** The pages of the guide, in the order of the list. */
internal enum class GuidePage(val id: String, val icon: String, val title: Int, val line: Int) {
    LEGEND(Route.Guide.PAGE_LEGEND, "legend_toggle", R.string.guide_legend_title, R.string.guide_legend_line),
    LIMITS(Route.Guide.PAGE_LIMITS, "visibility_off", R.string.guide_limits_title, R.string.guide_limits_line),
    HOW(Route.Guide.PAGE_HOW_IT_WORKS, "menu_book", R.string.guide_how_title, R.string.guide_how_line),
    LSPOSED(GUIDE_PAGE_LSPOSED, "extension", R.string.guide_lsposed_title, R.string.guide_lsposed_line),
    ;

    companion object {
        /** The page with [id], or null for an id that no page uses. */
        fun of(id: String): GuidePage? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The destination of [Route.Guide]: the list, the legend, the limits, how NightJar works, the LSPosed
 * guide, or a not-found page for an id that no page uses.
 */
@Composable
fun GuideRoute(page: String, navigator: FeatureNavigator, modifier: Modifier = Modifier) {
    when {
        page == Route.Guide.PAGE_HOME -> GuideHomePage(
            onOpen = { navigator.navigate(Route.Guide(it)) },
            onBack = navigator::back,
            modifier = modifier,
        )
        page == Route.Guide.PAGE_LEGEND -> LegendPage(onBack = navigator::back, modifier = modifier)
        page == Route.Guide.PAGE_LIMITS -> LimitsGuidePage(onBack = navigator::back, modifier = modifier)
        page == Route.Guide.PAGE_HOW_IT_WORKS -> HowItWorksGuidePage(
            onReplay = { navigator.navigate(Route.Welcome) },
            onBack = navigator::back,
            modifier = modifier,
        )
        page == GUIDE_PAGE_LSPOSED -> LsposedGuideScreen(onBack = navigator::back, modifier = modifier)
        else -> GuideNotFoundPage(
            onOpenList = { navigator.navigate(Route.Guide()) },
            onBack = navigator::back,
            modifier = modifier,
        )
    }
}

/** The frame of a guide page: top bar and scrolling content. */
@Composable
internal fun GuideFrame(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val spacing = NjMastTheme.spacing
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(NjMastTheme.colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        NjTopBar(title = title, onBack = onBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide, vertical = spacing.s),
            verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
        ) {
            content()
        }
    }
}

/** The list of guide pages. */
@Composable
internal fun GuideHomePage(onOpen: (String) -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    GuideFrame(
        title = stringResource(R.string.guide_title),
        onBack = onBack,
        modifier = modifier,
    ) {
        NjCard(flush = true) {
            GuidePage.entries.forEach { page ->
                NjRow(
                    title = stringResource(page.title),
                    sub = stringResource(page.line),
                    lead = { NjSymbol(name = page.icon, contentDescription = null, color = NjMastTheme.colors.text2) },
                    showChevron = true,
                    onClick = { onOpen(page.id) },
                )
            }
        }
    }
}

/** What NightJar cannot see, in the four groups of the public limits text. */
@Composable
internal fun LimitsGuidePage(onBack: () -> Unit, modifier: Modifier = Modifier) {
    GuideFrame(
        title = stringResource(R.string.how_limits_title),
        onBack = onBack,
        modifier = modifier,
    ) {
        LimitGroup.entries.forEach { group ->
            Column {
                NjSectionLabel(title = stringResource(group.title))
                NjCard(flush = true) {
                    HonestLimits.of(group).forEach { limit -> NjRow(title = stringResource(limit.text)) }
                }
            }
        }
    }
}

/** How NightJar works in four steps, with a button that replays the intro. */
@Composable
internal fun HowItWorksGuidePage(onReplay: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    GuideFrame(
        title = stringResource(R.string.guide_how_title),
        onBack = onBack,
        modifier = modifier,
    ) {
        Text(stringResource(R.string.guide_how_lead), style = NjMastTheme.type.body, color = colors.text2)
        NjCard(flush = true) {
            HOW_STEPS.forEach { (icon, title, line) ->
                NjRow(
                    title = stringResource(title),
                    sub = stringResource(line),
                    lead = { NjSymbol(name = icon, contentDescription = null, color = colors.primary) },
                )
            }
        }
        NjButton(
            text = stringResource(R.string.guide_how_replay),
            onClick = onReplay,
            style = NjButtonStyle.Tonal,
            icon = "replay",
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private val HOW_STEPS = listOf(
    Triple("sensors", R.string.guide_how_read, R.string.guide_how_read_line),
    Triple("rule", R.string.guide_how_check, R.string.guide_how_check_line),
    Triple("verified_user", R.string.guide_how_verdict, R.string.guide_how_verdict_line),
    Triple("shield", R.string.guide_how_act, R.string.guide_how_act_line),
)

/** A guide page id that no page uses: one sentence and a way back to the list. */
@Composable
internal fun GuideNotFoundPage(onOpenList: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    GuideFrame(title = stringResource(R.string.guide_title), onBack = onBack, modifier = modifier) {
        Text(
            stringResource(R.string.guide_not_found),
            style = NjMastTheme.type.body,
            color = NjMastTheme.colors.text1,
        )
        NjButton(
            text = stringResource(R.string.guide_open_list),
            onClick = onOpenList,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
