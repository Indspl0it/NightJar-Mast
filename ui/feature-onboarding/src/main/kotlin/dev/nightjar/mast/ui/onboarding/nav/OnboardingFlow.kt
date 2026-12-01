package dev.nightjar.mast.ui.onboarding.nav

import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.nightjar.mast.ui.onboarding.check.DeviceCheckScreen
import dev.nightjar.mast.ui.onboarding.guide.LsposedGuideScreen
import dev.nightjar.mast.ui.onboarding.level.LevelScreen
import dev.nightjar.mast.ui.onboarding.welcome.WelcomeScreen

/** The onboarding steps in order. */
enum class OnboardingStep {
    WELCOME,
    DEVICE_CHECK,
    LEVEL,
    ;

    /** The step after this one, or null after the last step. */
    fun next(): OnboardingStep? = entries.getOrNull(ordinal + 1)

    /** The step before this one, or null before the first step. */
    fun previous(): OnboardingStep? = entries.getOrNull(ordinal - 1)
}

/**
 * The back rule of the flow: the step that system back shows, or null when the flow does not
 * handle back. The flow never goes back past [start]: on the first step, back leaves the flow
 * (on Welcome in the first run, the shell then closes the app without storing the first-run
 * flag).
 */
fun backTarget(current: OnboardingStep, start: OnboardingStep): OnboardingStep? =
    if (current.ordinal <= start.ordinal) null else current.previous()

/**
 * The onboarding steps in one destination, with a slide between steps.
 *
 * The flow keeps its step in saved state, so a rotation keeps it. A new process starts at [start]
 * again (Welcome on the first run).
 *
 * @param start the first step of this flow.
 * @param replay true when the user opens onboarding again from the settings. Welcome then says
 *   "Next", and the flow never stores the first-run flag.
 * @param onFinished runs when the level is written.
 * @param onLeave runs when the user taps back on the first step of the flow.
 */
@Composable
fun OnboardingFlow(
    start: OnboardingStep,
    replay: Boolean,
    onFinished: () -> Unit,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var step by rememberSaveable { mutableStateOf(start) }
    // The LSPosed guide opens over the Access step and closes with back. It is not a step.
    var lsposedOpen by rememberSaveable { mutableStateOf(false) }
    val reducedMotion = rememberReducedMotion()
    val goBack = {
        val target = backTarget(step, start)
        if (target == null) onLeave() else step = target
    }
    BackHandler(enabled = !lsposedOpen && backTarget(step, start) != null) { goBack() }
    if (lsposedOpen) {
        BackHandler { lsposedOpen = false }
        LsposedGuideScreen(onBack = { lsposedOpen = false }, modifier = modifier)
        return
    }
    AnimatedContent(
        targetState = step,
        transitionSpec = { stepTransition(initialState, targetState, reducedMotion) },
        label = "onboarding step",
        modifier = modifier,
    ) { shown ->
        when (shown) {
            OnboardingStep.WELCOME -> WelcomeScreen(
                replay = replay,
                onGetStarted = { step = OnboardingStep.DEVICE_CHECK },
                animate = !reducedMotion,
            )
            OnboardingStep.DEVICE_CHECK -> DeviceCheckScreen(
                onContinue = { step = OnboardingStep.LEVEL },
                onBack = goBack,
                animate = !reducedMotion,
                onLsposedGuide = { lsposedOpen = true },
            )
            OnboardingStep.LEVEL -> LevelScreen(
                onDone = onFinished,
                onBack = goBack,
                animate = !reducedMotion,
            )
        }
    }
}

private fun stepTransition(from: OnboardingStep, to: OnboardingStep, reducedMotion: Boolean): ContentTransform {
    if (reducedMotion) return EnterTransition.None togetherWith ExitTransition.None
    val forward = to.ordinal > from.ordinal
    val sign = if (forward) 1 else -1
    val enter = slideInHorizontally(tween(STEP_MS)) { width -> sign * width / SLIDE_PART } + fadeIn(tween(STEP_MS))
    val exit = slideOutHorizontally(tween(STEP_MS)) { width -> -sign * width / SLIDE_PART } + fadeOut(tween(STEP_MS))
    return enter togetherWith exit
}

/** True when the system animator scale is 0 (the user turned animations off). */
@Composable
internal fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
}

private const val STEP_MS = 280
private const val SLIDE_PART = 4
