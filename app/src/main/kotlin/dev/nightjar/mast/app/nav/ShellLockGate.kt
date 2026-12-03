package dev.nightjar.mast.app.nav

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.icon.NjSymbolStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import dev.nightjar.mast.R
import dev.nightjar.mast.store.lock.LockState
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Test tag of the lock cover. */
internal const val LOCK_COVER_TAG: String = "shell_lock_cover"

/** Test tag of the box that holds the app content. */
internal const val LOCK_CONTENT_TAG: String = "shell_lock_content"

/**
 * Whether the gate composes the app content, and whether it covers it.
 *
 * @property composeContent The content is in the composition.
 * @property covered The lock cover is drawn over the content.
 */
internal data class LockGateDecision(val composeContent: Boolean, val covered: Boolean)

/**
 * Decides what the gate shows for [state].
 *
 * The content is not composed until the app is open for the first time in this composition
 * ([openedBefore] false and [state] [LockState.Locked]), so a locked cold start reads no data and
 * draws nothing behind the cover. After the first unlock, a relock covers the content but keeps
 * it composed, so the back stack and scroll positions stay.
 */
internal fun lockGateDecision(state: LockState, openedBefore: Boolean): LockGateDecision {
    val locked = state == LockState.Locked
    return LockGateDecision(composeContent = openedBefore || !locked, covered = locked)
}

/**
 * Remembers whether the content was open once. Plain field: written and read in composition. It
 * is saved with the instance state, so a rotation while the app is locked keeps it and the
 * content (with its back stack and scroll positions) stays composed behind the cover.
 */
internal class GateMemory {
    var openedBefore: Boolean = false

    companion object {
        /** Saves the one flag. */
        val Saver: Saver<GateMemory, Boolean> = Saver(
            save = { it.openedBefore },
            restore = { GateMemory().apply { openedBefore = it } },
        )
    }
}

/**
 * The app lock gate. It comes before all app content.
 *
 * While [lockState] is [LockState.Locked], an opaque cover hides the content, takes every touch
 * and hides the content from accessibility services. [LockState.Off] and [LockState.Unlocked]
 * show the content.
 *
 * - [CredentialSetup.READY]: the cover asks for authentication once when it appears (and again
 *   when the credential becomes able to prompt). Its unlock button asks again.
 * - [CredentialSetup.TRY]: the same, plus a button that calls [onOpenSecuritySettings].
 * - [CredentialSetup.ENROLL] and [CredentialSetup.SET_SCREEN_LOCK]: the phone has no credential
 *   that can unlock the app. The cover asks the user to set a screen lock, shows only the
 *   settings button and never prompts.
 *
 * The app stays locked in every case until a prompt succeeds. The caller reads
 * [credentialSetup] again each time the app starts.
 */
@Composable
internal fun ShellLockGate(
    lockState: LockState,
    credentialSetup: CredentialSetup,
    onUnlock: () -> Unit,
    onOpenSecuritySettings: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val memory = rememberSaveable(saver = GateMemory.Saver) { GateMemory() }
    val decision = lockGateDecision(lockState, memory.openedBefore)
    if (decision.composeContent) memory.openedBefore = true
    Box(modifier = modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        if (decision.composeContent) {
            val hidden = if (decision.covered) Modifier.clearAndSetSemantics { } else Modifier
            Box(modifier = Modifier.fillMaxSize().testTag(LOCK_CONTENT_TAG).then(hidden)) {
                content()
            }
        }
        if (decision.covered) {
            LockCover(
                credentialSetup = credentialSetup,
                onUnlock = onUnlock,
                onOpenSecuritySettings = onOpenSecuritySettings,
            )
        }
    }
}

/**
 * The opaque cover: the lock mark, the name, "Locked", the unlock button, the settings button when
 * the phone has no usable credential, and the line that monitoring keeps running.
 */
@Composable
private fun LockCover(
    credentialSetup: CredentialSetup,
    onUnlock: () -> Unit,
    onOpenSecuritySettings: () -> Unit,
) {
    val currentOnUnlock by rememberUpdatedState(onUnlock)
    val canPrompt = credentialSetup.canPrompt
    // Ask once when the cover appears with a credential that can prompt, or when the credential
    // becomes able to prompt. The unlock button asks again after a cancel.
    LaunchedEffect(canPrompt) {
        if (canPrompt) currentOnUnlock()
    }
    val showSettings = credentialSetup != CredentialSetup.READY
    val spacing = NjMastTheme.spacing
    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag(LOCK_COVER_TAG)
            .background(NjMastTheme.colors.bg)
            .pointerInput(Unit) {
                // This full-screen pointer node is hit at every point of the cover, and Compose
                // stops the hit test at the first sibling that is hit. So no touch reaches the
                // content below. Do not consume the changes here: this node gets the main pass
                // after the buttons, and a consumed move between down and up cancels their tap.
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent()
                    }
                }
            }
            .safeDrawingPadding()
            .padding(spacing.screenGap),
    ) {
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            LockRing()
            Text(
                text = stringResource(R.string.app_lock_brand),
                style = NjMastTheme.type.heroTitle,
                color = NjMastTheme.colors.text2,
                modifier = Modifier.padding(top = RING_TO_NAME_GAP),
            )
            Text(
                text = stringResource(R.string.app_lock_title),
                style = NjMastTheme.type.headline,
                color = NjMastTheme.colors.text1,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = spacing.xs).semantics { heading() },
            )
            if (!canPrompt) {
                Text(
                    text = stringResource(R.string.app_lock_setup_body),
                    style = NjMastTheme.type.body,
                    color = NjMastTheme.colors.text2,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = spacing.m),
                )
            }
        }
        Column(
            modifier = Modifier.align(Alignment.BottomCenter).widthIn(max = COVER_ACTION_WIDTH),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(spacing.s),
        ) {
            if (canPrompt) {
                NjButton(
                    text = stringResource(R.string.app_lock_unlock),
                    onClick = { currentOnUnlock() },
                    icon = "fingerprint",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (showSettings) {
                NjButton(
                    text = stringResource(R.string.app_lock_setup_open_settings),
                    onClick = onOpenSecuritySettings,
                    // Next to the unlock button, settings is the second choice.
                    style = if (canPrompt) NjButtonStyle.Text else NjButtonStyle.Primary,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Text(
                text = stringResource(R.string.app_lock_limit),
                style = NjMastTheme.type.sub,
                color = NjMastTheme.colors.text3,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = spacing.s),
            )
        }
    }
}

/**
 * The lock glyph in a round surface with two faint rings around it (the brand mark of the cover).
 * The rings are drawn with the line token of the theme.
 */
@Composable
private fun LockRing() {
    val colors = NjMastTheme.colors
    Box(
        modifier = Modifier
            .size(RING_OUTER)
            .drawBehind {
                val stroke = 1.dp.toPx()
                // Inner ring at full line colour, outer ring fainter, as in the mockup.
                drawCircle(
                    color = colors.line,
                    radius = size.minDimension / 2f - OUTER_RING_STEP.toPx(),
                    style = Stroke(width = stroke),
                )
                drawCircle(
                    color = colors.line.copy(alpha = colors.line.alpha * OUTER_RING_ALPHA),
                    radius = size.minDimension / 2f - stroke / 2f,
                    style = Stroke(width = stroke),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.size(RING_INNER).background(colors.surface1, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            NjSymbol(name = "lock", contentDescription = null, color = colors.text2, size = 38.dp, style = NjSymbolStyle.Active)
        }
    }
}

private val RING_INNER = 96.dp
private val RING_OUTER = 156.dp
private val OUTER_RING_STEP = 16.dp
private const val OUTER_RING_ALPHA = 0.6f
// The mockup puts the name 52 dp under the 96 dp disc: 22 dp under the outer ring.
private val RING_TO_NAME_GAP = 22.dp
private val COVER_ACTION_WIDTH = 360.dp
