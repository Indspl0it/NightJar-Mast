package dev.nightjar.mast.ui.settings.data

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.core.api.read.DownloadLogReader
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowAction
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.settings.R
import dev.nightjar.mast.ui.settings.home.RowDivider
import dev.nightjar.mast.ui.settings.home.SettingsSheetContribution
import dev.nightjar.mast.ui.settings.home.SettingsSheetKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Optional
import javax.inject.Inject

/** What the request log knows. */
sealed interface RequestLog {
    /** No download log is in this build yet. */
    data object NotAvailable : RequestLog

    /** The log failed to read. */
    data object Unknown : RequestLog

    /** The newest requests first. Empty when nothing was downloaded. */
    data class Entries(val entries: List<DownloadLogEntry>) : RequestLog
}

/** The state of the last map download. */
enum class DownloadState { NONE, OK, FAILED, BLOCKED }

/** The result of clearing the map data. */
sealed interface MapClearResult {
    /** Every map region is removed. */
    data object Done : MapClearResult

    /** [failed] regions stay on the phone: a file could not be removed. */
    data class Partial(val failed: Int) : MapClearResult {
        init {
            require(failed > 0) { "A partial clear has at least one failure: $failed" }
        }
    }

    /** The clear failed before it removed anything. */
    data object Failed : MapClearResult
}

/** Where the clear of the map data is. */
sealed interface MapClearStep {
    data object Idle : MapClearStep

    data object Running : MapClearStep

    data class Finished(val result: MapClearResult) : MapClearStep
}

/**
 * Removes the map regions that this phone stores. The app binds it. Without a binding the sheet
 * shows no clear control.
 */
interface MapCacheControl {
    /**
     * Removes every stored map region and stops the download that runs. The map loads new tiles the
     * next time the user views it.
     */
    suspend fun clear(): MapClearResult
}

/**
 * The state of the map data sheet.
 *
 * @property boxes The map areas that were downloaded, from the region box of each request.
 * @property lastAtMs The time of the newest request, or null.
 * @property clearAvailable True when the app can clear the map data.
 */
data class MapDataUiState(
    val loading: Boolean = true,
    val log: RequestLog = RequestLog.Unknown,
    val boxes: List<String> = emptyList(),
    val lastState: DownloadState = DownloadState.NONE,
    val lastAtMs: Long? = null,
    val regions: List<MapRegion> = emptyList(),
    val clearAvailable: Boolean = false,
    val clear: MapClearStep = MapClearStep.Idle,
)

/**
 * One map region on this phone.
 *
 * @property updatedMs The time of the last download of the region, or null when it is not known.
 */
data class MapRegion(val name: String, val bytes: Long, val updatedMs: Long? = null) {
    init {
        require(bytes >= 0) { "A region cannot have a negative size: $bytes" }
    }
}

/**
 * The map regions on this phone with their size. The app binds it. Without a binding the sheet
 * lists the regions that the request log names, without a size.
 */
interface MapRegionSource {
    /** The regions, then every change. */
    val regions: Flow<List<MapRegion>>
}

/** The map data sheet: map areas, download state and the request log. */
@HiltViewModel
class MapDataViewModel @Inject constructor(
    downloadLog: Optional<DownloadLogReader>,
    regionSource: Optional<MapRegionSource> = Optional.empty(),
    cache: Optional<MapCacheControl> = Optional.empty(),
) : ViewModel() {
    private val control: MapCacheControl? = cache.orElse(null)
    private val clearStep = MutableStateFlow<MapClearStep>(MapClearStep.Idle)

    private val regions: Flow<List<MapRegion>> = regionSource.orElse(null)?.regions
        ?.map { list -> list.sortedBy { it.name.lowercase() } }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(emptyList())
        }
        ?: flowOf(emptyList())

    private val log: Flow<RequestLog> = if (downloadLog.isPresent) {
        downloadLog.get().recent(LOG_LIMIT)
            .map<List<DownloadLogEntry>, RequestLog> { list -> RequestLog.Entries(list.sortedByDescending { it.tsMs }) }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(RequestLog.Unknown)
            }
    } else {
        flowOf(RequestLog.NotAvailable)
    }

    val uiState: StateFlow<MapDataUiState> = combine(log, regions, clearStep) { requests, list, step ->
        stateOf(requests).copy(regions = list, clearAvailable = control != null, clear = step)
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), MapDataUiState())

    /** Clears the map data at once. Does nothing while a clear runs or when this build cannot clear. */
    fun clearNow() {
        val target = control ?: return
        if (clearStep.value == MapClearStep.Running) return
        clearStep.value = MapClearStep.Running
        viewModelScope.launch {
            val result = try {
                target.clear()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                MapClearResult.Failed
            }
            clearStep.value = MapClearStep.Finished(result)
        }
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000

        /** The longest request log the sheet shows. */
        const val LOG_LIMIT: Int = 50

        private const val HTTP_OK_MIN = 200
        private const val HTTP_OK_MAX = 299

        fun stateOf(log: RequestLog): MapDataUiState {
            val entries = (log as? RequestLog.Entries)?.entries.orEmpty()
            val newest = entries.firstOrNull()
            return MapDataUiState(
                loading = false,
                log = log,
                boxes = entries.mapNotNull { it.regionBox?.trim()?.takeIf(String::isNotEmpty) }.distinct(),
                lastState = when {
                    newest == null -> DownloadState.NONE
                    newest.blocked -> DownloadState.BLOCKED
                    newest.status in HTTP_OK_MIN..HTTP_OK_MAX -> DownloadState.OK
                    else -> DownloadState.FAILED
                },
                lastAtMs = newest?.tsMs,
            )
        }
    }
}

/** The "Map data" sheet of the Settings screen. */
internal class MapDataSheetContribution @Inject constructor() : SettingsSheetContribution {
    override val key: SettingsSheetKey = SettingsSheetKey.MAP_DATA

    /** The row keeps its fixed second line: nothing on this sheet is a setting to summarize. */
    override val summary: Flow<String?> = flowOf(null)

    @Composable
    override fun Content(onClose: () -> Unit) {
        val viewModel: MapDataViewModel = hiltViewModel()
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        MapDataSheet(state = state, onClose = onClose, onClear = viewModel::clearNow)
    }
}

/** The map data sheet without a view model, for screenshot tests. */
@Composable
fun MapDataSheet(
    state: MapDataUiState,
    onClose: () -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
    onClear: () -> Unit = {},
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val context = LocalContext.current
    NjSheetScaffold(paneTitle = stringResource(R.string.settings_data_map_title), onDismiss = onClose) {
        Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
            NjSheetTitle(
                title = stringResource(R.string.settings_data_map_title),
            )
            val regionCount = if (state.regions.isNotEmpty()) state.regions.size else state.boxes.size
            val totalBytes = state.regions.takeIf { it.isNotEmpty() }?.sumOf { it.bytes }
            NjCard(raised = true) {
                Row(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.l)) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(regionCount.toString(), style = type.bigNumber, color = colors.text1)
                        Text(stringResource(R.string.settings_data_map_regions), style = type.rowSub, color = colors.text2)
                    }
                    if (totalBytes != null) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(Formatter.formatShortFileSize(context, totalBytes), style = type.bigNumber, color = colors.text1)
                            Text(stringResource(R.string.settings_data_map_on_phone), style = type.rowSub, color = colors.text2)
                        }
                    }
                }
            }

            NjSectionLabel(title = stringResource(R.string.settings_data_map_regions_title))
            RegionList(state, zone)
            MapClearControls(state, onClear)

            NjSectionLabel(title = stringResource(R.string.settings_data_log_title))
            RequestLogList(state, zone)

            NjButton(
                text = stringResource(R.string.settings_data_done),
                onClick = onClose,
                style = NjButtonStyle.Primary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** The downloaded regions. With no region source, the regions that the request log names. */
@Composable
private fun RegionList(state: MapDataUiState, zone: ZoneId) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val context = LocalContext.current
    when {
        state.regions.isNotEmpty() -> NjCard(flush = true, raised = true) {
            state.regions.forEachIndexed { index, region ->
                if (index > 0) RowDivider()
                NjRow(
                    title = region.name,
                    sub = region.updatedMs?.let { stringResource(R.string.settings_data_map_region_updated, formatDay(it, zone)) },
                    end = Formatter.formatShortFileSize(context, region.bytes),
                    lead = { NjRowLead(icon = "map") },
                )
            }
        }
        state.boxes.isNotEmpty() -> NjCard(flush = true, raised = true) {
            state.boxes.forEachIndexed { index, box ->
                if (index > 0) RowDivider()
                NjRow(title = box, lead = { NjRowLead(icon = "map") })
            }
        }
        else -> Text(stringResource(R.string.settings_data_map_boxes_none), style = type.rowSub, color = colors.text3)
    }
}

/**
 * The clear control. It shows while the phone stores map data, while a clear runs, and after a clear
 * with its result. A clear that did not finish shows the control again, so the user starts it again.
 */
@Composable
private fun MapClearControls(state: MapDataUiState, onClear: () -> Unit) {
    if (!state.clearAvailable) return
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val stored = state.regions.isNotEmpty() || state.boxes.isNotEmpty()
    when (val step = state.clear) {
        MapClearStep.Idle -> if (stored) ClearRow(onClear)
        MapClearStep.Running -> Text(
            stringResource(R.string.settings_data_map_clear_running),
            style = type.rowSub,
            color = colors.text2,
        )
        is MapClearStep.Finished -> Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
            Text(
                text = when (val result = step.result) {
                    MapClearResult.Done -> stringResource(R.string.settings_data_map_clear_done)
                    is MapClearResult.Partial ->
                        pluralStringResource(R.plurals.settings_data_map_clear_partial, result.failed, result.failed)
                    MapClearResult.Failed -> stringResource(R.string.settings_data_map_clear_failed)
                },
                style = type.rowSub,
                color = colors.text2,
            )
            if (step.result !is MapClearResult.Done && stored) ClearRow(onClear)
        }
    }
}

@Composable
private fun ClearRow(onClear: () -> Unit) {
    NjCard(flush = true, raised = true) {
        NjRow(
            title = stringResource(R.string.settings_data_map_clear_title),
            sub = null,
            actions = listOf(
                NjRowAction(
                    label = stringResource(R.string.settings_data_map_clear_button),
                    onClick = onClear,
                    icon = "delete",
                ),
            ),
        )
    }
}

@Composable
private fun RequestLogList(state: MapDataUiState, zone: ZoneId) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val context = LocalContext.current
    when (val log = state.log) {
        RequestLog.NotAvailable ->
            Text(stringResource(R.string.settings_data_not_available), style = type.rowSub, color = colors.text3)
        RequestLog.Unknown ->
            Text(stringResource(R.string.settings_data_unknown), style = type.rowSub, color = colors.text3)
        is RequestLog.Entries -> if (log.entries.isEmpty()) {
            Text(stringResource(R.string.settings_data_log_empty), style = type.rowSub, color = colors.text3)
        } else {
            NjCard(flush = true, raised = true) {
                log.entries.forEachIndexed { index, entry ->
                    if (index > 0) RowDivider()
                    val outcome = stringResource(outcomeOf(entry))
                    val name = entry.regionBox?.trim()?.takeIf(String::isNotEmpty) ?: entry.host
                    NjRow(
                        title = stringResource(R.string.settings_data_log_row_title, name, outcome),
                        sub = formatTime(entry.tsMs, zone),
                        end = if (entry.blocked) null else Formatter.formatShortFileSize(context, entry.bytesIn),
                    )
                }
            }
        }
    }
}

@StringRes
private fun outcomeOf(entry: DownloadLogEntry): Int = when {
    entry.blocked -> R.string.settings_data_log_blocked
    entry.status == HTTP_NOT_MODIFIED -> R.string.settings_data_log_no_change
    entry.status in HTTP_OK_RANGE -> R.string.settings_data_log_downloaded
    else -> R.string.settings_data_log_failed
}

private const val HTTP_NOT_MODIFIED = 304
private val HTTP_OK_RANGE = 200..299

private fun formatDay(ms: Long, zone: ZoneId): String =
    runCatching {
        DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()).withZone(zone).format(Instant.ofEpochMilli(ms))
    }.getOrDefault("")

private fun formatTime(ms: Long, zone: ZoneId): String =
    runCatching {
        DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.getDefault()).withZone(zone).format(Instant.ofEpochMilli(ms))
    }.getOrDefault("")
