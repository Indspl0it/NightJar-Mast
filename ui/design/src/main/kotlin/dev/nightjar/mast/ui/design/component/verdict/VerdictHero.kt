package dev.nightjar.mast.ui.design.component.verdict

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.kit.NjBadgeTone
import dev.nightjar.mast.ui.design.component.kit.NjHeaderCard
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.glyph.VerdictGlyph

private val TAG_GLYPH = 16.dp

/** Tone of the header card badge for this state. Only suspicious and threat are severity marks. */
internal fun HeroState.badgeTone(): NjBadgeTone = when (this) {
    HeroState.AllClear -> NjBadgeTone.Ok
    HeroState.WorthALook -> NjBadgeTone.Mid
    HeroState.LikelyAttack -> NjBadgeTone.Hi
    HeroState.Starting, HeroState.Partial, HeroState.UnknownVerdict -> NjBadgeTone.Neutral
}

/** Filled icon of the header card badge for this state (the Status mockups: clear, watch, attack). */
internal fun HeroState.badgeIcon(): String = when (this) {
    HeroState.AllClear -> "verified_user"
    HeroState.WorthALook -> "shield"
    HeroState.LikelyAttack -> "gpp_maybe"
    HeroState.Starting -> "hourglass_top"
    HeroState.Partial -> "info"
    HeroState.UnknownVerdict -> "help"
}

/**
 * The verdict at the top of the Status screen, as a header card: a tonal badge with a filled icon, the
 * title and the one-line [sentence], and an optional tonal [action] at the end. It replaces the old
 * ring. The state comes from [heroStateOf], so the card agrees with the evidence below it.
 *
 * - Secure is calm green. Suspicious and threat are the screen's one severity mark.
 * - Starting, partial data and unknown verdict are neutral: not a fault, and never a clear
 *   result either.
 * - A blank [title] shows the word of the state. A blank [sentence] is left out.
 * - [animate] is kept for old callers. The card does not animate.
 */
@Composable
fun VerdictHero(
    verdict: VerdictLevel?,
    monitoring: Monitoring,
    checks: List<CheckStatus>,
    sentence: String,
    modifier: Modifier = Modifier,
    title: String? = null,
    action: HeroAction? = null,
    @Suppress("UNUSED_PARAMETER") animate: Boolean = true,
) {
    VerdictHero(
        state = heroStateOf(verdict, monitoring, checks),
        sentence = sentence,
        modifier = modifier,
        title = title,
        action = action,
    )
}

/** Same as the overload above, for a caller that already has the [HeroState]. */
@Composable
fun VerdictHero(
    state: HeroState,
    sentence: String,
    modifier: Modifier = Modifier,
    title: String? = null,
    action: HeroAction? = null,
    @Suppress("UNUSED_PARAMETER") animate: Boolean = true,
    below: (@Composable () -> Unit)? = null,
) {
    val word = stringResource(state.wordRes())
    val shownTitle = title?.takeIf { it.isNotBlank() } ?: word
    NjHeaderCard(
        title = shownTitle,
        icon = state.badgeIcon(),
        tone = state.badgeTone(),
        modifier = modifier,
        subLines = listOf(sentence),
        actionLabel = action?.label,
        onAction = action?.onClick,
        below = below,
    )
}

/**
 * A verdict tag (kit.css `.n-tag.bad`): a 16 dp verdict glyph and the tag text on the neutral
 * `surface3` background. The text uses `text1`, never a severity colour, and the background is never
 * a severity fill.
 *
 * A blank [text] shows the verdict word, so the glyph never stands alone. TalkBack reads the verdict
 * word, then the text when it says more.
 *
 * @param verdict the verdict the glyph shows.
 * @param text the tag text, for example "Threat".
 */
@Composable
fun VerdictTag(
    verdict: VerdictLevel,
    text: String,
    modifier: Modifier = Modifier,
) {
    val word = stringResource(verdict.wordRes())
    val shown = text.ifBlank { word }
    val spoken = spokenLabel(word, shown)
    NjTag(
        text = shown,
        emphasis = true,
        modifier = modifier.clearAndSetSemantics { contentDescription = spoken },
        leading = { VerdictGlyph(kind = verdict.glyphKind(), size = TAG_GLYPH) },
    )
}
