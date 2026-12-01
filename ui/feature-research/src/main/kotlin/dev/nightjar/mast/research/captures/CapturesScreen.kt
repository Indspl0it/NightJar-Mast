package dev.nightjar.mast.research.captures

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
import dev.nightjar.mast.research.ui.ResearchMonoRow
import dev.nightjar.mast.research.ui.ResearchScaffold
import dev.nightjar.mast.research.ui.ResearchStat
import dev.nightjar.mast.research.ui.ResearchStats
import dev.nightjar.mast.ui.design.component.kit.NjBanner
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R
import java.time.ZoneId
import javax.inject.Inject

/** The Captures screen with its view model. */
@Composable
fun CapturesRoute(navigator: FeatureNavigator, viewModel: CapturesViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(state.shareLocation) {
        val location = state.shareLocation ?: return@LaunchedEffect
        shareLocation(context, location)
        viewModel.shared()
    }
    LaunchedEffect(state.export) {
        val ready = state.export as? DevExport.Ready ?: return@LaunchedEffect
        shareLocation(context, ready.location)
        viewModel.exportShared()
    }
    LaunchedEffect(state.openReplay) {
        if (state.openReplay) {
            viewModel.openHandled()
            navigator.navigate(ResearchRoute.Replay)
        }
    }
    CapturesScreen(
        state = state,
        onBack = navigator::back,
        actions = CapturesActions(
            onOpen = viewModel::open,
            onShare = viewModel::share,
            onDelete = viewModel::delete,
            onRefresh = viewModel::refresh,
            onDismiss = viewModel::dismissFailure,
            onExport = viewModel::startExport,
        ),
    )
}

/** What the Captures controls do. */
data class CapturesActions(
    val onOpen: (String) -> Unit,
    val onShare: (String) -> Unit,
    val onDelete: (String) -> Unit,
    val onRefresh: () -> Unit,
    val onDismiss: () -> Unit,
    val onExport: () -> Unit,
)

/** The Captures screen without a view model, for previews and tests. */
@Composable
fun CapturesScreen(
    state: CapturesUiState,
    onBack: () -> Unit,
    actions: CapturesActions,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    ResearchScaffold(
        title = stringResource(R.string.research_captures_title),
        subtitle = stringResource(R.string.research_captures_summary),
        onBack = onBack,
    ) {
        Failure(state, actions)
        if (state.available && !state.listFailed && !state.loading) {
            ResearchStats(
                listOf(
                    ResearchStat(state.captures.size.toString(), stringResource(R.string.research_captures_stat_captures)),
                    ResearchStat(ResearchFormat.megabytes(state.totalBytes), stringResource(R.string.research_captures_stat_size)),
                    ResearchStat(state.importedCount.toString(), stringResource(R.string.research_captures_stat_imported)),
                ),
            )
        }
        NjSectionLabel(
            title = stringResource(R.string.research_captures_saved),
            aside = if (state.captures.size > 1) stringResource(R.string.research_captures_newest_first) else null,
        )
        when {
            !state.available -> NjEmptyLine(stringResource(R.string.research_captures_not_available))
            state.listFailed -> Unit
            state.loading -> NjEmptyLine(stringResource(R.string.research_captures_working))
            state.captures.isEmpty() -> NjEmptyLine(stringResource(R.string.research_captures_empty))
            else -> NjGroupedList(items = state.captures) { capture ->
                CaptureRow(capture, busy = state.busyId == capture.id, anyBusy = state.busyId != null, actions = actions, zone = zone)
            }
        }
        NjSectionLabel(title = stringResource(R.string.research_captures_export))
        NjGroupedList(items = listOf(state.export)) { export -> ExportRow(export, actions.onExport) }
    }
}

@Composable
private fun Failure(state: CapturesUiState, actions: CapturesActions) {
    when {
        state.listFailed -> NjBanner(
            text = stringResource(R.string.research_captures_list_failed),
            icon = "sync_problem",
            actionLabel = stringResource(R.string.research_captures_read_again),
            onAction = actions.onRefresh,
        )
        state.failure != null -> NjBanner(
            text = stringResource(
                when (state.failure.action) {
                    CaptureAction.SHARE -> R.string.research_captures_failed_share
                    CaptureAction.DELETE -> R.string.research_captures_failed_delete
                    CaptureAction.OPEN -> R.string.research_captures_failed_open
                },
                state.failure.name,
            ),
            icon = "sync_problem",
            actionLabel = stringResource(R.string.research_captures_dismiss),
            onAction = actions.onDismiss,
        )
    }
}

@Composable
private fun CaptureRow(capture: SavedCapture, busy: Boolean, anyBusy: Boolean, actions: CapturesActions, zone: ZoneId) {
    ResearchMonoRow(
        title = capture.name,
        sub = stringResource(
            R.string.research_captures_row_sub,
            ResearchFormat.dayAndClock(capture.savedAtMs, zone),
            ResearchFormat.bytes(capture.bytes),
        ),
        trail = {
            NjTag(
                text = stringResource(
                    if (capture.kind == CaptureKind.LIVE_LOG) R.string.research_captures_kind_live else R.string.research_captures_kind_imported,
                ),
            )
        },
        below = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                NjButton(
                    text = stringResource(R.string.research_captures_open),
                    onClick = { actions.onOpen(capture.id) },
                    style = NjButtonStyle.Text,
                    icon = "open_in_new",
                    enabled = !anyBusy,
                    compact = true,
                )
                NjButton(
                    text = stringResource(R.string.research_captures_share),
                    onClick = { actions.onShare(capture.id) },
                    style = NjButtonStyle.Text,
                    icon = "share",
                    enabled = !anyBusy,
                    compact = true,
                )
                NjButton(
                    text = stringResource(R.string.research_captures_delete),
                    onClick = { actions.onDelete(capture.id) },
                    style = NjButtonStyle.Text,
                    icon = "delete",
                    enabled = !anyBusy,
                    compact = true,
                )
            }
            if (busy) {
                Text(
                    text = stringResource(R.string.research_captures_working),
                    style = NjMastTheme.type.rowSub,
                    color = NjMastTheme.colors.text3,
                )
            }
        },
    )
}

@Composable
private fun ExportRow(export: DevExport, onExport: () -> Unit) {
    val sub = when (export) {
        DevExport.Idle, is DevExport.Ready -> stringResource(R.string.research_captures_export_idle)
        DevExport.Running -> stringResource(R.string.research_captures_export_running)
        DevExport.Empty -> stringResource(R.string.research_captures_export_empty)
        DevExport.Failed -> stringResource(R.string.research_captures_export_failed)
        DevExport.NotAvailable -> stringResource(R.string.research_captures_export_not_available)
    }
    val enabled = export != DevExport.Running && export != DevExport.NotAvailable
    ResearchMonoRow(
        title = stringResource(R.string.research_captures_export_title),
        mono = false,
        sub = sub,
        lead = "ios_share",
        trail = {
            NjButton(
                text = stringResource(R.string.research_captures_export_button),
                onClick = onExport,
                style = NjButtonStyle.Tonal,
                enabled = enabled,
                compact = true,
            )
        },
    )
}

/**
 * Opens the share sheet for a file at [location]. Only a content URI can be shared with other apps;
 * another location does nothing. A phone with no app that takes the file keeps the file where it is.
 */
internal fun shareLocation(context: Context, location: String) {
    val uri = runCatching { Uri.parse(location) }.getOrNull() ?: return
    if (uri.scheme != "content") return
    val send = Intent(Intent.ACTION_SEND)
        .setType("application/octet-stream")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val chooser = Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(chooser)
    } catch (_: ActivityNotFoundException) {
        // No app can take the file. It stays on the phone.
    }
}

/** The Captures screen in the Research tools. */
internal class CapturesTool @Inject constructor() : ResearchTool {
    override val id: String = "captures"
    override val titleRes: Int = R.string.research_captures_title
    override val summaryRes: Int = R.string.research_captures_summary
    override val icon: String = "save"
    override val order: Int = 10
    override val group: ResearchToolGroup = ResearchToolGroup.CAPTURE
    override val route: ResearchRoute = ResearchRoute.Capture

    @Composable
    override fun Content(route: ResearchRoute, navigator: FeatureNavigator) {
        CapturesRoute(navigator = navigator)
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class CapturesToolModule {
    @Binds
    @IntoSet
    abstract fun tool(tool: CapturesTool): ResearchTool
}
