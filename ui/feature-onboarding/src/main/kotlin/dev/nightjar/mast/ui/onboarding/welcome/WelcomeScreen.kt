package dev.nightjar.mast.ui.onboarding.welcome

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.R

/**
 * The first onboarding step: what NightJar does and what it needs. The layout follows the approved
 * design: the app mark, the name, the headline, one line, three feature rows, a requirements card,
 * the page dots and one button.
 *
 * @param replay true when the user opens onboarding again from Settings. The button then reads
 *   "Next". This screen never writes the first-run state in any mode.
 * @param onGetStarted opens the access step.
 * @param animate kept for the callers of the flow. The screen has no motion.
 */
@Composable
@Suppress("UNUSED_PARAMETER")
fun WelcomeScreen(
    replay: Boolean,
    onGetStarted: () -> Unit,
    modifier: Modifier = Modifier,
    animate: Boolean = true,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val spacing = NjMastTheme.spacing
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide, vertical = spacing.l),
            verticalArrangement = Arrangement.spacedBy(spacing.m),
        ) {
            Box(
                modifier = Modifier.size(MARK).background(colors.primaryContainer, NjMastTheme.shapes.card),
                contentAlignment = Alignment.Center,
            ) {
                NjSymbol(name = "cell_tower", contentDescription = null, color = colors.primary, size = MARK_ICON)
            }
            Text(stringResource(R.string.welcome_name), style = type.body, color = colors.text2)
            Text(
                text = stringResource(R.string.welcome_headline),
                style = type.heroTitle,
                color = colors.text1,
                modifier = Modifier.semantics { heading() },
            )
            Text(stringResource(R.string.welcome_lead), style = type.body, color = colors.text2)
            Column(verticalArrangement = Arrangement.spacedBy(spacing.l), modifier = Modifier.padding(top = spacing.s)) {
                FEATURES.forEach { feature ->
                    Row(horizontalArrangement = Arrangement.spacedBy(spacing.m)) {
                        NjSymbol(name = feature.icon, contentDescription = null, color = colors.primary)
                        Column(verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
                            Text(stringResource(feature.title), style = type.rowTitle, color = colors.text1)
                            Text(stringResource(feature.text), style = type.sub, color = colors.text2)
                        }
                    }
                }
            }
            Requirements()
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.screenSide).padding(bottom = spacing.m),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(spacing.m),
        ) {
            PageDots(selected = 0)
            NjButton(
                text = stringResource(if (replay) R.string.welcome_next else R.string.welcome_continue),
                onClick = onGetStarted,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private class Feature(val icon: String, val title: Int, val text: Int)

private val FEATURES = listOf(
    Feature("radar", R.string.welcome_detection_title, R.string.welcome_detection_text),
    Feature("tune", R.string.welcome_hardening_title, R.string.welcome_hardening_text),
    Feature("terminal", R.string.welcome_research_title, R.string.welcome_research_text),
)

/** What the app needs: root is required, the two modules are optional. */
@Composable
private fun Requirements() {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface1, NjMastTheme.shapes.card)
            .padding(NjMastTheme.spacing.m),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        Text(stringResource(R.string.welcome_requirements), style = type.sub, color = colors.text3)
        REQUIREMENTS.forEach { (name, value) ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(name), style = type.body, color = colors.text1)
                Text(stringResource(value), style = type.body, color = colors.text2, textAlign = TextAlign.End)
            }
        }
    }
}

private val REQUIREMENTS = listOf(
    R.string.welcome_req_root to R.string.welcome_req_root_value,
    R.string.welcome_req_lsposed to R.string.welcome_req_lsposed_value,
    R.string.welcome_req_boot to R.string.welcome_req_boot_value,
)

/** Three page dots. The current page is a wide pill in `primary`; the others are `surface3` circles. */
@Composable
private fun PageDots(selected: Int) {
    val colors = NjMastTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(DOT_GAP), verticalAlignment = Alignment.CenterVertically) {
        repeat(DOTS) { index ->
            if (index == selected) {
                Box(Modifier.width(PILL_WIDTH).height(DOT).background(colors.primary, RoundedCornerShape(DOT)))
            } else {
                Spacer(Modifier.size(DOT).background(colors.surface3, CircleShape))
            }
        }
    }
}

private val MARK = 56.dp
private val MARK_ICON = 32.dp
private val DOT = 6.dp
private val DOT_GAP = 8.dp
private val PILL_WIDTH = 20.dp
private const val DOTS = 3
