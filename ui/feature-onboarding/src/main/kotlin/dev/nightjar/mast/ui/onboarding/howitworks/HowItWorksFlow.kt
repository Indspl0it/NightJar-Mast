package dev.nightjar.mast.ui.onboarding.howitworks

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.nav.OnboardingFlow
import dev.nightjar.mast.ui.onboarding.nav.OnboardingStep
import dev.nightjar.mast.ui.onboarding.nav.rememberReducedMotion
import dev.nightjar.mast.ui.onboarding.welcome.WelcomeScreen

/**
 * The Welcome, Device check and Level destinations.
 *
 * The mode comes from the first-run flag, not from the route: after the first run the three
 * destinations show the read-only replay "How NightJar works", which ends on "What NightJar can't
 * see". Before the first run they show normal onboarding. While the flag is not known the screen
 * shows only the background.
 */
@Composable
fun HowItWorksFlow(
    start: HowItWorksPage,
    navigator: FeatureNavigator,
    modifier: Modifier = Modifier,
    viewModel: HowItWorksViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    when (state.firstRunComplete) {
        null -> Box(modifier.fillMaxSize().background(NjMastTheme.colors.bg))
        false -> OnboardingFlow(
            start = start.onboardingStep(),
            replay = false,
            onFinished = {
                viewModel.completeFirstRun()
                navigator.back()
            },
            onLeave = navigator::back,
            modifier = modifier,
        )
        true -> ReplayPages(start, state, navigator, modifier)
    }
}

@Composable
private fun ReplayPages(
    start: HowItWorksPage,
    state: HowItWorksUiState,
    navigator: FeatureNavigator,
    modifier: Modifier,
) {
    val first = rememberSaveable { HowItWorksEntry.consume() ?: start }
    var page by rememberSaveable { mutableStateOf(first) }
    val reducedMotion = rememberReducedMotion()
    val back: () -> Unit = {
        val previous = page.previous()
        if (page == first || previous == null) navigator.back() else page = previous
    }
    val next: () -> Unit = { page.next()?.let { page = it } ?: navigator.back() }
    BackHandler(onBack = back)
    AnimatedContent(
        targetState = page,
        modifier = modifier.fillMaxSize(),
        transitionSpec = {
            if (reducedMotion) {
                EnterTransition.None togetherWith ExitTransition.None
            } else {
                val forward = targetState.ordinal > initialState.ordinal
                val sign = if (forward) 1 else -1
                (slideInHorizontally { sign * it / SLIDE_PART } + fadeIn()) togetherWith
                    (slideOutHorizontally { -sign * it / SLIDE_PART } + fadeOut())
            }
        },
        label = "howItWorks",
    ) { current ->
        when (current) {
            HowItWorksPage.WELCOME -> WelcomeScreen(replay = true, onGetStarted = next, animate = !reducedMotion)
            HowItWorksPage.DEVICE_CHECK -> ReplayDeviceCheck(onNext = next, onBack = back, animate = !reducedMotion)
            HowItWorksPage.LEVEL -> ReplayLevel(
                level = state.level,
                onChange = { navigator.navigate(Route.Protect) },
                onNext = next,
                onBack = back,
            )
            HowItWorksPage.LIMITS -> LimitsPage(probe = state.probe, onDone = navigator::back, onBack = back)
        }
    }
}

/** The onboarding step of a page. The limits page has none, so it starts at Welcome. */
internal fun HowItWorksPage.onboardingStep(): OnboardingStep = when (this) {
    HowItWorksPage.WELCOME, HowItWorksPage.LIMITS -> OnboardingStep.WELCOME
    HowItWorksPage.DEVICE_CHECK -> OnboardingStep.DEVICE_CHECK
    HowItWorksPage.LEVEL -> OnboardingStep.LEVEL
}

private const val SLIDE_PART = 4
