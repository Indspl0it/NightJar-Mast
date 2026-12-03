package dev.nightjar.mast.ui.design.component.kit

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Kit sheet geometry: surface 1, 28 dp top corners, 36 x 4 dp grab handle. */
private val SHEET_PADDING_TOP = 8.dp
private val SHEET_PADDING_BOTTOM = 24.dp
private val SHEET_GAP = 18.dp
private val HANDLE_MARGIN_TOP = 8.dp
private val HANDLE_MARGIN_BOTTOM = 4.dp
private const val SHEET_TITLE_SIZE = 18
private const val SHEET_TITLE_LINE = 24

/**
 * Kit bottom sheet layout: a `scrim` over the screen and a `surface1` sheet at
 * the bottom with 28 dp top corners, a 36 x 4 dp handle in `text4`, 16 dp side padding and 18 dp gaps.
 *
 * The scaffold is stateless. The caller shows it and removes it. A tap on the scrim calls
 * [onDismiss], and TalkBack offers the scrim as a "Close" button. The sheet scrolls when its
 * content is taller than the screen, so do not put a lazy list inside it. Taps on the sheet do not
 * reach the scrim.
 *
 * The system back gesture also calls [onDismiss]. TalkBack announces [paneTitle] when the sheet
 * opens and keeps focus order inside the sheet before it moves on. A blank [paneTitle] is a
 * programming error: TalkBack users need to hear what opened.
 */
@Composable
fun NjSheetScaffold(
    paneTitle: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    require(paneTitle.isNotBlank()) { "A sheet needs a pane title." }
    BackHandler(onBack = onDismiss)
    val colors = NjMastTheme.colors
    val closeLabel = stringResource(R.string.design_kit_close)
    Box(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.scrim)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = closeLabel,
                    role = Role.Button,
                    onClick = onDismiss,
                )
                .semantics { contentDescription = closeLabel },
        )
        NjSheetSurface(paneTitle = paneTitle, content = content)
    }
}

@Composable
private fun BoxScope.NjSheetSurface(paneTitle: String, content: @Composable ColumnScope.() -> Unit) {
    val colors = NjMastTheme.colors
    val handle = NjMastTheme.sizes.sheetHandle
    Column(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .background(colors.surface1, NjMastTheme.shapes.sheet)
            .semantics {
                this.paneTitle = paneTitle
                isTraversalGroup = true
            }
            // Taps on the sheet stop here, so they never reach the scrim below.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent()
                }
            }
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(
                start = NjMastTheme.spacing.l,
                end = NjMastTheme.spacing.l,
                top = SHEET_PADDING_TOP,
                bottom = SHEET_PADDING_BOTTOM,
            ),
        verticalArrangement = Arrangement.spacedBy(SHEET_GAP),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(top = HANDLE_MARGIN_TOP, bottom = HANDLE_MARGIN_BOTTOM)
                .size(handle)
                .background(colors.text4, NjMastTheme.shapes.pill),
        )
        content()
    }
}

/**
 * Title block of a sheet (kit `.sheet h2` and `.lead-text`): the title (18 sp medium) and, under it,
 * the effect line in 13 sp `text2` that says what the control below does. Both wrap. A blank title
 * draws nothing.
 */
@Composable
fun NjSheetTitle(
    title: String,
    modifier: Modifier = Modifier,
    effect: String? = null,
) {
    if (title.isBlank()) return
    val colors = NjMastTheme.colors
    val titleStyle = NjMastTheme.type.heroTitle.copy(fontSize = SHEET_TITLE_SIZE.sp, lineHeight = SHEET_TITLE_LINE.sp)
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = title, style = titleStyle, color = colors.text1, modifier = Modifier.semantics { heading() })
        if (!effect.isNullOrBlank()) {
            Text(text = effect, style = NjMastTheme.type.sub, color = colors.text2)
        }
    }
}
