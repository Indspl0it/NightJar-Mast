package dev.nightjar.mast.ui.onboarding.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjIconButton
import dev.nightjar.mast.ui.design.icon.NjLogo
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.R

/** The number of onboarding steps. */
internal const val ONBOARDING_STEPS: Int = 3

/**
 * The frame of every onboarding step: the wordmark and the step bars on top, the scrolling [content],
 * then one primary button.
 *
 * @param step the step number, 1 to [ONBOARDING_STEPS].
 * @param onBack goes to the step before, or null on the first step.
 * @param extraAction an optional quiet action above the primary button, for example "Share result".
 */
@Composable
internal fun OnboardingFrame(
    step: Int,
    ctaText: String,
    onCta: () -> Unit,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    ctaEnabled: Boolean = true,
    extraAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = NjMastTheme.colors
    val spacing = NjMastTheme.spacing
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = if (onBack != null) spacing.xs else spacing.screenSide, end = spacing.screenSide),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                NjIconButton(
                    icon = "arrow_back",
                    contentDescription = stringResource(R.string.onboarding_back),
                    onClick = onBack,
                )
            }
            NjLogo(size = LOGO)
            Spacer(Modifier.width(spacing.s))
            Text(stringResource(R.string.onboarding_wordmark), style = NjMastTheme.type.brand, color = colors.text1)
            Spacer(Modifier.weight(1f))
            StepBars(step)
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide),
            verticalArrangement = Arrangement.spacedBy(spacing.m),
            content = content,
        )
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.screenSide),
            verticalArrangement = Arrangement.spacedBy(spacing.xs),
        ) {
            extraAction?.invoke()
            NjButton(
                text = ctaText,
                onClick = onCta,
                enabled = ctaEnabled,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** The title of a step. */
@Composable
internal fun StepTitle(text: String, lead: String? = null) {
    val colors = NjMastTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
        Text(
            text = text,
            style = NjMastTheme.type.headline,
            color = colors.text1,
            modifier = Modifier.semantics { heading() },
        )
        if (!lead.isNullOrBlank()) Text(lead, style = NjMastTheme.type.sub, color = colors.text2)
    }
}

/** The step bars with "n of 3" in mono. */
@Composable
private fun StepBars(step: Int) {
    val colors = NjMastTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(BAR_GAP)) {
        repeat(ONBOARDING_STEPS) { index ->
            Box(
                modifier = Modifier
                    .size(width = BAR_WIDTH, height = BAR_HEIGHT)
                    .background(if (index < step) colors.primary else colors.surface4, RoundedCornerShape(BAR_HEIGHT)),
            )
        }
        Spacer(Modifier.width(NjMastTheme.spacing.xs))
        Text(
            text = stringResource(R.string.onboarding_step_of, step, ONBOARDING_STEPS),
            style = NjMastTheme.type.mono,
            color = colors.text3,
        )
    }
}

private val LOGO = 30.dp
private val BAR_WIDTH = 22.dp
private val BAR_HEIGHT = 4.dp
private val BAR_GAP = 4.dp
