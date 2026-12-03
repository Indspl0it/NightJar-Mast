package dev.nightjar.mast.ui.incident.export

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.core.api.ui.sheet
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.sheet.ExportFormat
import dev.nightjar.mast.ui.design.component.sheet.ExportSheet
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.incident.R
import dev.nightjar.mast.ui.incident.detail.ui.clockLabel
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The export sheet, wired to its view model and the Android share sheet. */
@Composable
fun ExportSheetRoute(route: Route.ExportSheet, navigator: FeatureNavigator) {
    val vm: ExportViewModel = hiltViewModel()
    LaunchedEffect(route.incidentId, route.range) { vm.open(route.incidentId, route.range) }
    val state by vm.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current = state ?: return
    val ready = current.share as? ShareState.Ready
    LaunchedEffect(ready) {
        if (ready != null) vm.onShareSheet(openShareSheet(context, ready.location))
    }
    ExportSheetContent(
        state = current,
        onRange = vm::selectRange,
        onFormat = vm::selectFormat,
        onMask = vm::setMask,
        onLocation = vm::setLocation,
        onShare = vm::share,
        onDismiss = navigator::back,
        onShareRecent = { item ->
            scope.launch {
                item.location?.let { openShareSheet(context, it) }
                // The file can be gone by now: read the list again either way.
                vm.refreshRecent()
            }
        },
    )
}

/** The sheet body. Share is a no-op while no exporter is bound or a file is being built. */
@Composable
fun ExportSheetContent(
    state: ExportUiState,
    onRange: (ExportRange) -> Unit,
    onFormat: (ExportFormat) -> Unit,
    onMask: (Boolean) -> Unit,
    onLocation: (Boolean) -> Unit,
    onShare: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onShareRecent: (RecentExport) -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    ExportSheet(
        subtitle = "",
        ranges = state.ranges.map { resources.getString(it.labelRes()) },
        selectedRange = state.ranges.indexOf(state.range),
        onRangeChange = { index -> state.ranges.getOrNull(index)?.let(onRange) },
        format = state.format,
        onFormatChange = onFormat,
        maskIdentifiers = state.maskIdentifiers,
        onMaskIdentifiersChange = onMask,
        includeLocation = state.includeLocation,
        onIncludeLocationChange = onLocation,
        sizeLine = statusLine(context, state),
        onShare = {
            if (state.share != ShareState.Unavailable && state.share != ShareState.Building) onShare()
        },
        onDismiss = onDismiss,
        modifier = modifier,
        unavailable = state.pcapBlock?.let { mapOf(ExportFormat.EvidencePack to resources.getString(reasonOf(it))) }
            ?: emptyMap(),
        footer = if (state.recent.isEmpty()) null else { { RecentExportsList(state.recent, onShareRecent) } },
    )
}

/**
 * The newest earlier exports. A file that is still on the phone can be shared again. A removed file
 * says so and does nothing on tap.
 */
@Composable
private fun RecentExportsList(items: List<RecentExport>, onShare: (RecentExport) -> Unit) {
    val context = LocalContext.current
    Column {
        Text(
            text = stringResource(R.string.export_recent_title),
            style = NjMastTheme.type.rowSub,
            color = NjMastTheme.colors.text2,
            modifier = Modifier.semantics { heading() },
        )
        items.forEach { item ->
            NjRow(
                title = clockLabel(item.atMs, ZoneId.systemDefault()) + " · " + dayLabel(item.atMs),
                sub = recentLine(context, item),
                lead = { NjRowLead(icon = if (item.available) "description" else "history") },
                showChevron = item.available,
                onClick = if (item.available) { { onShare(item) } } else null,
            )
        }
    }
}

/** The line under a recent export: its type and size, or that the file was removed. */
internal fun recentLine(context: Context, item: RecentExport): String {
    val extension = item.extension
    return if (item.available && extension != null) {
        context.getString(R.string.export_recent_ready, extension.uppercase(), size(context, item.bytes))
    } else {
        context.getString(R.string.export_recent_removed)
    }
}

/** The text that says why the evidence pack is not offered. */
internal fun reasonOf(block: PcapBlock): Int = when (block) {
    PcapBlock.ENCRYPTED_LOGS -> R.string.export_pcap_encrypted_logs
    PcapBlock.NO_MODEM_LOG -> R.string.export_pcap_no_modem_log
    PcapBlock.TIER_UNKNOWN -> R.string.export_pcap_tier_unknown
}

/**
 * The line under the choices: progress, result, warnings, the size of the built file, or the size
 * estimate before the file is made. Empty while nothing is known; the sheet then says that the size
 * is not known yet.
 */
internal fun statusLine(context: Context, state: ExportUiState): String {
    val parts = ArrayList<String>()
    when (val share = state.share) {
        ShareState.Idle -> state.estimate?.let { estimate ->
            parts += when {
                estimate.bytes == 0L -> context.getString(R.string.export_empty)
                estimate.upperBound -> context.getString(R.string.export_estimate_up_to, size(context, estimate.bytes))
                else -> context.getString(R.string.export_estimate_about, size(context, estimate.bytes))
            }
        }
        ShareState.Building -> parts += when (val step = state.progress) {
            is ExportProgress.Reading ->
                context.getString(R.string.export_progress_reading, NumberFormat.getIntegerInstance().format(step.records))
            ExportProgress.Saving -> context.getString(R.string.export_progress_saving)
            else -> context.getString(R.string.export_building)
        }
        is ShareState.Ready -> parts += builtLine(context, state, share.bytes, R.string.export_ready)
        is ShareState.Shared -> parts += builtLine(context, state, share.bytes, R.string.export_shared)
        ShareState.Empty -> parts += context.getString(R.string.export_empty)
        is ShareState.Failed -> parts += context.getString(R.string.export_failed)
        ShareState.Unavailable -> parts += context.getString(R.string.export_unavailable)
    }
    if (!state.maskIdentifiers) parts += context.getString(R.string.export_unmasked_warning)
    // One part per line: the size line has no full stop, so a space would run both parts together.
    return parts.joinToString("\n")
}

/**
 * The line of a built file: where it was saved, or the plain result line. A failed save adds its own
 * line, because the file is still ready to share.
 */
private fun builtLine(context: Context, state: ExportUiState, bytes: Long, @StringRes plain: Int): String {
    val shown = size(context, bytes)
    return when (state.progress) {
        ExportProgress.Saved -> context.getString(R.string.export_saved, shown)
        ExportProgress.SaveFailed ->
            context.getString(plain, shown) + "\n" + context.getString(R.string.export_save_failed)
        else -> context.getString(plain, shown)
    }
}

private fun size(context: Context, bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

/** The label of a range on the range control. */
internal fun ExportRange.labelRes(): Int = when (this) {
    ExportRange.INCIDENT -> R.string.export_range_incident
    ExportRange.SHOWN -> R.string.export_range_shown
    ExportRange.DAY -> R.string.export_range_day
    ExportRange.WEEK -> R.string.export_range_week
}

private fun dayLabel(ms: Long): String = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
    .format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

/**
 * Opens the Android share sheet for a written file. The exporter gives a content URI; any other
 * location is refused, because a file path cannot be shared safely. Returns false when nothing
 * could open.
 *
 * The media type comes from the file name extension, not from the content provider: the provider
 * resolves the file on the disk. The intent is built and sent on the IO dispatcher, because reading
 * the chooser title and resolving the activity touch the disk. The chooser starts as its own task
 * from the application context, so no view of the sheet is touched off the main thread.
 */
internal suspend fun openShareSheet(context: Context, location: String): Boolean = withContext(Dispatchers.IO) {
    val uri = Uri.parse(location)
    if (uri.scheme != "content") return@withContext false
    val app = context.applicationContext
    val send = Intent(Intent.ACTION_SEND)
        .setType(mimeTypeOf(uri.lastPathSegment))
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = ClipData.newRawUri(null, uri)
    val chooser = Intent.createChooser(send, app.getString(R.string.export_chooser))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        app.startActivity(chooser)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    }
}

/** The media type of an export file named [name], from its extension. */
internal fun mimeTypeOf(name: String?): String {
    val extension = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
    return when (extension) {
        "pdf" -> "application/pdf"
        "txt" -> "text/plain"
        "pcap" -> "application/vnd.tcpdump.pcap"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }
}

/** The export sheet destination, for one incident or for the last 7 days. */
class ExportFeatureGraph @Inject constructor() : FeatureGraph {
    override val id: String = "export"

    override fun register(registry: DestinationRegistry) {
        registry.sheet<Route.ExportSheet> { route, navigator -> ExportSheetRoute(route, navigator) }
    }
}

/** Adds the export graph to the app navigation. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ExportGraphModule {
    @Binds
    @IntoSet
    abstract fun exportGraph(graph: ExportFeatureGraph): FeatureGraph
}
