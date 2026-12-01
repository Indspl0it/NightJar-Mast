package dev.nightjar.mast.research.nv

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.research.ui.ResearchFormat
import dev.nightjar.mast.research.ui.ResearchTile
import dev.nightjar.mast.research.ui.ResearchTopBar
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.component.kit.NjTopBarAction
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R
import javax.inject.Inject
import kotlin.math.max

/** The NV explorer with its view model. Back goes up one level, then leaves the tool. */
@Composable
fun NvExplorerRoute(
    onBack: () -> Unit,
    viewModel: NvExplorerViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val canGoUp = state.openFile != null || state.path != NvExplorerUiState.ROOT
    BackHandler(enabled = canGoUp, onBack = viewModel::up)
    NvExplorerScreen(
        state = state,
        onBack = if (canGoUp) viewModel::up else onBack,
        onOpenDir = viewModel::open,
        onOpenFile = viewModel::openFile,
        onRefresh = viewModel::refresh,
        writeSection = { entry, file ->
            NvWriteSection(
                path = entry.path,
                current = file.bytes,
                writable = NvExplorerViewModel.canWrite(file),
            )
        },
    )
}

/** The NV explorer without a view model, for previews and tests. */
@Composable
fun NvExplorerScreen(
    state: NvExplorerUiState,
    onBack: () -> Unit,
    onOpenDir: (String) -> Unit,
    onOpenFile: (EfsEntry) -> Unit,
    onRefresh: () -> Unit,
    writeSection: @Composable (EfsEntry, FileState.Read) -> Unit = { _, _ -> },
) {
    Column(modifier = Modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        ResearchTopBar(
            title = stringResource(R.string.research_nv_title),
            subtitle = stringResource(R.string.research_nv_subtitle),
            onBack = onBack,
            actions = if (state.available) {
                listOf(NjTopBarAction("refresh", stringResource(R.string.research_nv_refresh), onRefresh))
            } else {
                emptyList()
            },
        )
        if (!state.available) {
            NjEmptyLine(
                text = stringResource(R.string.research_nv_not_available),
                modifier = Modifier.padding(horizontal = NjMastTheme.spacing.screenSide),
            )
            return@Column
        }
        Breadcrumb(state, onOpenDir)
        val file = state.openFile
        if (file != null) {
            FileDetail(file, state.file, writeSection, Modifier.weight(1f))
        } else {
            DirList(state, onOpenDir, onOpenFile, Modifier.weight(1f))
        }
    }
}

/** A dump row is the offset, two gaps and the ASCII gap, and 4 characters for each byte. */
private const val DUMP_FIXED_CHARS = 7
private const val DUMP_CHARS_PER_BYTE = 4

/**
 * The path as parts with a chevron between them. A folder part opens that folder; the last part of a
 * file path is the file and does nothing. The row scrolls sideways, so a long path never wraps.
 */
@Composable
private fun Breadcrumb(state: NvExplorerUiState, onOpenDir: (String) -> Unit) {
    val colors = NjMastTheme.colors
    val full = state.openFile?.path ?: state.path
    val parts = full.split('/').filter { it.isNotEmpty() }
    val fileOpen = state.openFile != null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = NjMastTheme.spacing.screenSide, vertical = NjMastTheme.spacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Crumb("/", last = parts.isEmpty(), onClick = { onOpenDir(NvExplorerUiState.ROOT) })
        parts.forEachIndexed { index, part ->
            NjSymbol(name = "chevron_right", contentDescription = null, color = colors.text3)
            val prefix = "/" + parts.take(index + 1).joinToString("/")
            val last = index == parts.lastIndex
            Crumb(part, last = last, onClick = { if (!(last && fileOpen)) onOpenDir(prefix) })
        }
    }
}

@Composable
private fun Crumb(text: String, last: Boolean, onClick: () -> Unit) {
    val colors = NjMastTheme.colors
    Text(
        text = text,
        style = NjMastTheme.type.mono,
        color = if (last) colors.text1 else colors.text2,
        modifier = Modifier
            .clip(NjMastTheme.shapes.chip)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 6.dp),
    )
}

@Composable
private fun DirList(
    state: NvExplorerUiState,
    onOpenDir: (String) -> Unit,
    onOpenFile: (EfsEntry) -> Unit,
    modifier: Modifier,
) {
    val gutter = NjMastTheme.spacing.screenSide
    when (val dir = state.dir) {
        DirState.Loading -> NjEmptyLine(
            stringResource(R.string.research_nv_loading),
            modifier = modifier.padding(horizontal = gutter),
        )
        is DirState.Failed -> NjEmptyLine(
            stringResource(R.string.research_nv_list_failed) + " " + stringResource(failureText(dir.reason)),
            modifier = modifier.padding(horizontal = gutter),
        )
        is DirState.Listed -> Column(modifier = modifier.padding(horizontal = gutter)) {
            if (dir.entries.isEmpty()) {
                NjEmptyLine(stringResource(R.string.research_nv_empty))
            } else {
                NjSectionLabel(
                    title = stringResource(R.string.research_nv_folder),
                    aside = pluralStringResource(R.plurals.research_nv_items, dir.entries.size, dir.entries.size),
                )
                LazyColumn(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .clip(NjMastTheme.shapes.card)
                        .background(NjMastTheme.colors.surface1),
                ) {
                    items(dir.entries, key = { it.path }) { entry ->
                        NjRow(
                            title = entry.name,
                            sub = entrySub(entry, state.policies[entry.path]),
                            lead = { NjRowLead(icon = if (entry.isDirectory) "folder" else "description") },
                            showChevron = true,
                            onClick = { if (entry.isDirectory) onOpenDir(entry.path) else onOpenFile(entry) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FileDetail(
    entry: EfsEntry,
    file: FileState?,
    writeSection: @Composable (EfsEntry, FileState.Read) -> Unit,
    modifier: Modifier,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = NjMastTheme.spacing.screenSide)
            .padding(bottom = NjMastTheme.spacing.xl),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        when (file) {
            null, FileState.Loading -> NjEmptyLine(stringResource(R.string.research_nv_loading))
            is FileState.Failed -> NjEmptyLine(
                stringResource(R.string.research_nv_read_failed) + " " + stringResource(failureText(file.reason)),
            )
            is FileState.Read -> {
                NjSectionLabel(
                    title = stringResource(R.string.research_nv_file),
                    aside = stringResource(R.string.research_nv_file_size, entry.name, ResearchFormat.bytes(entry.size ?: file.bytes.size.toLong())),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s), verticalAlignment = Alignment.CenterVertically) {
                    if (file.policy?.allowListed == true) NjTag(text = stringResource(R.string.research_nv_badge_profile))
                    else Text(stringResource(R.string.research_nv_no_profile), style = type.rowSub, color = colors.text3)
                }
                ResearchTile(title = stringResource(R.string.research_nv_decoded)) {
                    file.policy?.label?.let { Text(it, style = type.rowTitle, color = colors.text1) }
                    Text(
                        text = file.decoded ?: stringResource(
                            if (file.policy?.encoding == null) R.string.research_nv_no_encoding else R.string.research_nv_too_short,
                        ),
                        style = type.mono,
                        color = colors.text2,
                    )
                }
                ResearchTile(title = stringResource(R.string.research_nv_raw)) {
                    // A row of the dump has as many bytes as fit the width, so the lines never wrap or cut.
                    BoxWithConstraints {
                        val measurer = rememberTextMeasurer()
                        val charWidth = remember(type.mono, measurer) {
                            max(1, measurer.measure("0", type.mono).size.width)
                        }
                        val density = LocalDensity.current
                        val chars = with(density) { maxWidth.toPx() } / charWidth
                        val rowBytes = ((chars - DUMP_FIXED_CHARS) / DUMP_CHARS_PER_BYTE).toInt()
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (file.bytes.isEmpty()) {
                                Text(stringResource(R.string.research_nv_file_empty), style = type.rowSub, color = colors.text3)
                            }
                            NvFormat.hexDump(file.bytes, rowBytes = rowBytes).forEach { line ->
                                Text(line, style = type.mono, color = colors.text2, softWrap = false)
                            }
                            if (file.truncated || file.bytes.size > NvFormat.MAX_DUMP_BYTES) {
                                Text(stringResource(R.string.research_nv_truncated), style = type.rowSub, color = colors.text3)
                            }
                        }
                    }
                }
                writeSection(entry, file)
            }
        }
    }
}

@Composable
private fun entrySub(entry: EfsEntry, policy: NvPolicy?): String {
    val base = when {
        entry.isDirectory -> stringResource(R.string.research_nv_folder)
        entry.size != null -> ResearchFormat.bytes(entry.size)
        else -> stringResource(R.string.research_nv_size_unknown)
    }
    return when {
        policy?.allowListed == true -> "$base · ${stringResource(R.string.research_nv_badge_profile)}"
        else -> base
    }
}

/** The NV explorer in the Research tools. */
internal class NvExplorerTool @Inject constructor() : ResearchTool {
    override val id: String = "nv-explorer"
    override val titleRes: Int = R.string.research_nv_title
    override val summaryRes: Int = R.string.research_nv_summary
    override val icon: String = "memory"
    override val order: Int = 10
    override val group: ResearchToolGroup = ResearchToolGroup.MODEM
    override val route: ResearchRoute = ResearchRoute.NvExplorer

    @Composable
    override fun Content(route: ResearchRoute, navigator: FeatureNavigator) {
        NvExplorerRoute(onBack = navigator::back)
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class NvExplorerToolModule {
    @Binds
    @IntoSet
    abstract fun tool(tool: NvExplorerTool): ResearchTool
}

/** The message that says why a read failed. */
@StringRes
internal fun failureText(reason: EfsFailure): Int = when (reason) {
    EfsFailure.NOT_ALLOWED -> R.string.research_nv_fail_not_allowed
    EfsFailure.NO_ANSWER -> R.string.research_nv_fail_no_answer
    EfsFailure.NOT_SUPPORTED -> R.string.research_nv_fail_not_supported
    EfsFailure.NOT_FOUND -> R.string.research_nv_fail_not_found
    EfsFailure.MODEM_REFUSED -> R.string.research_nv_fail_modem_refused
    EfsFailure.FAILED -> R.string.research_nv_fail_other
}
