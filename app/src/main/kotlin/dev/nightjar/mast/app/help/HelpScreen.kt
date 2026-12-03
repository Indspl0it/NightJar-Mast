package dev.nightjar.mast.app.help

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.R
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** The most pages the back stack keeps. Older pages drop off, so a link loop cannot fill memory. */
private const val MAX_BACK_STACK = 32

/** The widest that a screenshot shows, so that it stays readable on a tablet. */
private val MAX_IMAGE_WIDTH = 420.dp

/**
 * The help viewer: one bundled page at a time, with links to other bundled pages and a back stack.
 * It reads only the files of [loader] on [ioDispatcher]. It never opens a network connection.
 *
 * @param startPage The first page. An unknown page shows the "not in the app" state.
 * @param onClose Called when the user goes back from the first page.
 */
@Composable
fun HelpScreen(
    startPage: String,
    loader: HelpLoader,
    ioDispatcher: CoroutineDispatcher,
    onClose: () -> Unit,
) {
    val stack = rememberSaveable(
        saver = listSaver(save = { it.toList() }, restore = { mutableStateListOf(*it.toTypedArray()) }),
    ) { mutableStateListOf(startPage) }
    val page = stack.lastOrNull() ?: startPage
    val goBack: () -> Unit = {
        if (stack.size > 1) stack.removeAt(stack.lastIndex) else onClose()
    }
    BackHandler(enabled = stack.size > 1) { goBack() }
    val document by produceState<HelpDocument?>(initialValue = null, page) {
        value = null
        value = withContext(ioDispatcher) { loader.load(page) }
    }
    val open: (String) -> Unit = { next ->
        if (next != page) {
            stack.add(next)
            while (stack.size > MAX_BACK_STACK) stack.removeAt(0)
        }
    }
    HelpPage(document = document, loader = loader, ioDispatcher = ioDispatcher, onBack = goBack, onOpen = open)
}

/** The stateless page: the top bar and the blocks. [document] is null while the page loads. */
@Composable
fun HelpPage(
    document: HelpDocument?,
    loader: HelpLoader,
    ioDispatcher: CoroutineDispatcher,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val colors = NjMastTheme.colors
    val spacing = NjMastTheme.spacing
    Column(Modifier.fillMaxSize().background(colors.bg).safeDrawingPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(end = spacing.m)) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                NjSymbol(name = "arrow_back", contentDescription = stringResource(R.string.help_back), color = colors.text1)
            }
            Text(
                text = stringResource(R.string.help_title),
                style = NjMastTheme.type.topTitle,
                color = colors.text1,
                modifier = Modifier.semantics { heading() },
            )
        }
        when (document) {
            null -> Message(stringResource(R.string.help_loading))
            is HelpDocument.Missing -> Message(stringResource(R.string.help_page_missing))
            is HelpDocument.Loaded -> LazyColumn(
                contentPadding = PaddingValues(horizontal = spacing.l, vertical = spacing.m),
                verticalArrangement = Arrangement.spacedBy(spacing.m),
                modifier = Modifier.fillMaxSize(),
            ) {
                itemsIndexed(document.blocks) { _, block ->
                    HelpBlockView(block, loader, ioDispatcher, onOpen)
                }
                item { Message(stringResource(R.string.help_offline_note)) }
            }
        }
    }
}

@Composable
private fun Message(text: String) {
    Text(
        text = text,
        style = NjMastTheme.type.body,
        color = NjMastTheme.colors.text2,
        modifier = Modifier.padding(NjMastTheme.spacing.l),
    )
}

/** One block of a page. */
@Composable
fun HelpBlockView(block: HelpBlock, loader: HelpLoader, ioDispatcher: CoroutineDispatcher, onOpen: (String) -> Unit) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val spacing = NjMastTheme.spacing
    when (block) {
        is HelpBlock.Heading -> Text(
            text = rich(block.inlines, onOpen),
            style = if (block.level <= 1) type.headline else type.cardTitle,
            color = colors.text1,
            modifier = Modifier.semantics { heading() },
        )
        is HelpBlock.Paragraph -> Text(rich(block.inlines, onOpen), style = type.body, color = colors.text1)
        is HelpBlock.Bullets -> Column(verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
            block.items.forEach { item -> ListRow("•", item, onOpen) }
        }
        is HelpBlock.Numbered -> Column(verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
            block.items.forEachIndexed { index, item -> ListRow("${block.start + index}.", item, onOpen) }
        }
        is HelpBlock.Quote -> NjCard { Text(rich(block.inlines, onOpen), style = type.body, color = colors.text1) }
        is HelpBlock.CodeBlock -> NjCard {
            Text(
                text = block.text,
                style = type.mono,
                color = colors.text1,
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            )
        }
        is HelpBlock.Table -> HelpTable(block, onOpen)
        is HelpBlock.Image -> HelpImage(block, loader, ioDispatcher)
    }
}

@Composable
private fun ListRow(marker: String, item: List<HelpInline>, onOpen: (String) -> Unit) {
    val spacing = NjMastTheme.spacing
    Row(horizontalArrangement = Arrangement.spacedBy(spacing.s)) {
        Text(marker, style = NjMastTheme.type.body, color = NjMastTheme.colors.text2)
        Text(rich(item, onOpen), style = NjMastTheme.type.body, color = NjMastTheme.colors.text1)
    }
}

/**
 * A table as a list of cards: one card per row, each cell under its column name. This reads well
 * at a large font size and with TalkBack, where a wide grid does not fit.
 */
@Composable
private fun HelpTable(table: HelpBlock.Table, onOpen: (String) -> Unit) {
    val spacing = NjMastTheme.spacing
    Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
        table.rows.forEach { row ->
            NjCard {
                Column(verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
                    row.forEachIndexed { column, cell ->
                        val name = table.header.getOrNull(column).orEmpty()
                        if (name.isNotEmpty()) {
                            Text(rich(name, onOpen), style = NjMastTheme.type.rowSub, color = NjMastTheme.colors.text2)
                        }
                        Text(rich(cell, onOpen), style = NjMastTheme.type.body, color = NjMastTheme.colors.text1)
                    }
                }
            }
        }
    }
}

/** A bundled screenshot, or its description when the image is not in the APK. */
@Composable
private fun HelpImage(block: HelpBlock.Image, loader: HelpLoader, ioDispatcher: CoroutineDispatcher) {
    val bitmap by produceState<ImageBitmap?>(initialValue = null, block.asset) {
        value = block.asset?.let { asset ->
            withContext(ioDispatcher) { loader.image(asset)?.let(::decode) }
        }
    }
    val image = bitmap
    if (image != null) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Image(
                bitmap = image,
                contentDescription = block.alt.ifBlank { null },
                contentScale = ContentScale.Fit,
                modifier = Modifier.widthIn(max = MAX_IMAGE_WIDTH).fillMaxWidth(),
            )
        }
    } else {
        NjCard {
            Text(
                text = stringResource(R.string.help_image_missing, block.alt.ifBlank { stringResource(R.string.help_image_untitled) }),
                style = NjMastTheme.type.rowSub,
                color = NjMastTheme.colors.text2,
            )
        }
    }
}

/** Decodes [bytes], down-sampled so that the image is at most about 1 600 pixels on its long side. */
internal fun decode(bytes: ByteArray): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_DECODED_SIDE) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
}

private const val MAX_DECODED_SIDE = 1_600

/** [inlines] as styled text with clickable page links. */
@Composable
private fun rich(inlines: List<HelpInline>, onOpen: (String) -> Unit): AnnotatedString {
    val colors = NjMastTheme.colors
    val mono = NjMastTheme.type.mono
    val linkStyles = remember(colors) {
        TextLinkStyles(SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline))
    }
    return remember(inlines, linkStyles, mono, onOpen) {
        buildAnnotatedString {
            inlines.forEach { piece ->
                when (piece) {
                    is HelpInline.Text -> append(piece.text)
                    is HelpInline.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(piece.text) }
                    is HelpInline.Code -> withStyle(mono.toSpanStyle()) { append(piece.text) }
                    is HelpInline.PageLink -> withLink(
                        LinkAnnotation.Clickable(tag = piece.page, styles = linkStyles) { onOpen(piece.page) },
                    ) { append(piece.text) }
                }
            }
        }
    }
}
