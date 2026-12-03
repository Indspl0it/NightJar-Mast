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
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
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

/**
 * The state of the map data sheet.
 *
 * @property boxes The map areas that were downloaded, from the region box of each request.
 * @property lastAtMs The time of the newest request, or null.
 */
data class MapDataUiState(
    val loading: Boolean = true,
    val log: RequestLog = RequestLog.Unknown,
    val boxes: List<String> = emptyList(),
    val lastState: DownloadState = DownloadState.NONE,
    val lastAtMs: Long? = null,
    val regions: List<MapRegion> = emptyList(),
    /** The regions of the signed list that the user can add, and that are not on the phone. */
    val available: List<AvailableRegion> = emptyList(),
    /** True while the list of regions to add is open. */
    val addOpen: Boolean = false,
)

/** What a map region on this phone is now. */
enum class MapRegionState {
    /** The region file is complete. */
    READY,

    /** The region file downloads now. */
    DOWNLOADING,

    /** The region file is wanted and waits for the next download run. */
    WAITING,

    /** The region file failed its hash check. The user can download it again. */
    FAILED_CHECK,

    /** A box that an earlier version downloaded. A complete region file replaces it. */
    OLD_BOX,
}

/**
 * One map region on this phone.
 *
 * @property updatedMs The time of the last download of the region, or null when it is not known.
 * @property id The key that [MapRegionSource.remove] takes, or null when the region cannot be removed.
 * @property percent The progress of a download from 0 to 100, or null.
 */
data class MapRegion(
    val name: String,
    val bytes: Long,
    val updatedMs: Long? = null,
    val id: String? = null,
    val state: MapRegionState = MapRegionState.READY,
    val percent: Int? = null,
) {
    init {
        require(bytes >= 0) { "A region cannot have a negative size: $bytes" }
        require(percent == null || percent in 0..PERCENT_MAX) { "A progress is from 0 to $PERCENT_MAX: $percent" }
    }

    private companion object {
        const val PERCENT_MAX = 100
    }
}

/** One region of the signed list that is not on the phone. [bytes] is the size of its file. */
data class AvailableRegion(val id: String, val name: String, val bytes: Long) {
    init {
        require(bytes >= 0) { "A region cannot have a negative size: $bytes" }
    }
}

/**
 * The map regions on this phone with their size, and the actions on them. The app binds it. Without a
 * binding the sheet lists the regions that the request log names, without a size and without actions.
 */
interface MapRegionSource {
    /** The regions, then every change. */
    val regions: Flow<List<MapRegion>>

    /** The regions of the signed list that are not on the phone, then every change. Empty while the phone has no list. */
    val available: Flow<List<AvailableRegion>>

    /** Adds region [id] of the list: its file downloads and the size limit keeps it. */
    suspend fun add(id: String)

    /** Downloads region [id] again after its file failed the hash check. */
    suspend fun downloadAgain(id: String)

    /** Removes the region or box with the key [id], with its files. */
    suspend fun remove(id: String)
}

/** The map data sheet: map areas, download state and the request log. */
@HiltViewModel
class MapDataViewModel @Inject constructor(
    downloadLog: Optional<DownloadLogReader>,
    regionSource: Optional<MapRegionSource> = Optional.empty(),
) : ViewModel() {
    private val source: MapRegionSource? = regionSource.orElse(null)
    private val addOpen = MutableStateFlow(false)
    private val regions: Flow<List<MapRegion>> = source?.regions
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

    private val available: Flow<List<AvailableRegion>> = source?.available
        ?.map { list -> list.sortedBy { it.name.lowercase() } }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(emptyList())
        }
        ?: flowOf(emptyList())

    val uiState: StateFlow<MapDataUiState> = combine(log, regions, available, addOpen) { requests, list, more, open ->
        stateOf(requests).copy(regions = list, available = more, addOpen = open)
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), MapDataUiState())

    /** Opens or closes the list of regions to add. Nothing downloads until the user picks one. */
    fun onToggleAdd() {
        addOpen.value = !addOpen.value
    }

    /** The user picked region [id] to add. The list closes. */
    fun onAdd(id: String) {
        val target = source ?: return
        addOpen.value = false
        viewModelScope.launch {
            try {
                target.add(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A region that cannot be added shows no row. The user can pick it again.
            }
        }
    }

    /** The user asked to download region [id] again after its file failed the check. It starts at once. */
    fun onDownloadAgain(id: String) {
        val target = source ?: return
        viewModelScope.launch {
            try {
                target.downloadAgain(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The row stays failed, so the user sees it and can ask again.
            }
        }
    }

    /** The user removed the region or box with the key [id]. It goes at once. */
    fun onRemove(id: String) {
        val target = source ?: return
        viewModelScope.launch {
            try {
                target.remove(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The row stays, so the user sees that it is still on the phone and can remove it again.
            }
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
        MapDataSheet(
            state = state,
            onClose = onClose,
            onToggleAdd = viewModel::onToggleAdd,
            onAdd = viewModel::onAdd,
            onRemove = viewModel::onRemove,
            onDownloadAgain = viewModel::onDownloadAgain,
        )
    }
}

/** The map data sheet without a view model, for screenshot tests. */
@Composable
fun MapDataSheet(
    state: MapDataUiState,
    onClose: () -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
    onToggleAdd: () -> Unit = {},
    onAdd: (String) -> Unit = {},
    onRemove: (String) -> Unit = {},
    onDownloadAgain: (String) -> Unit = {},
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
            RegionList(state, zone, onRemove, onDownloadAgain)
            AddRegion(state, onToggleAdd, onAdd)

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
private fun RegionList(
    state: MapDataUiState,
    zone: ZoneId,
    onRemove: (String) -> Unit,
    onDownloadAgain: (String) -> Unit,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val context = LocalContext.current
    when {
        state.regions.isNotEmpty() -> NjCard(flush = true, raised = true) {
            state.regions.forEachIndexed { index, region ->
                if (index > 0) RowDivider()
                val removeLabel = stringResource(R.string.settings_data_map_remove)
                val againLabel = stringResource(R.string.settings_data_map_download_again)
                NjRow(
                    title = region.name,
                    sub = regionSub(region, zone),
                    end = Formatter.formatShortFileSize(context, region.bytes),
                    lead = { NjRowLead(icon = "map") },
                    actions = region.id?.let { id ->
                        listOfNotNull(
                            NjRowAction(label = againLabel, onClick = { onDownloadAgain(id) })
                                .takeIf { region.state == MapRegionState.FAILED_CHECK },
                            NjRowAction(label = removeLabel, onClick = { onRemove(id) }),
                        )
                    }.orEmpty(),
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

/** The second line of a region row: the progress, the wait, the old box note or the day of the last download. */
@Composable
private fun regionSub(region: MapRegion, zone: ZoneId): String? = when (region.state) {
    MapRegionState.DOWNLOADING -> stringResource(R.string.settings_data_map_region_downloading, region.percent ?: 0)
    MapRegionState.WAITING -> stringResource(R.string.settings_data_map_region_waiting)
    MapRegionState.FAILED_CHECK -> stringResource(R.string.settings_data_map_region_failed)
    MapRegionState.OLD_BOX -> stringResource(R.string.settings_data_map_region_old_box)
    MapRegionState.READY ->
        region.updatedMs?.let { stringResource(R.string.settings_data_map_region_updated, formatDay(it, zone)) }
}

/** The "Add a region" button and, when open, the regions of the signed list that are not on the phone. */
@Composable
private fun AddRegion(state: MapDataUiState, onToggleAdd: () -> Unit, onAdd: (String) -> Unit) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val context = LocalContext.current
    NjButton(
        text = stringResource(if (state.addOpen) R.string.settings_data_map_add_close else R.string.settings_data_map_add),
        onClick = onToggleAdd,
        style = NjButtonStyle.Secondary,
        modifier = Modifier.fillMaxWidth(),
    )
    if (!state.addOpen) return
    NjSectionLabel(title = stringResource(R.string.settings_data_map_available_title))
    if (state.available.isEmpty()) {
        Text(stringResource(R.string.settings_data_map_available_none), style = type.rowSub, color = colors.text3)
        return
    }
    val addLabel = stringResource(R.string.settings_data_map_add_action)
    NjCard(flush = true, raised = true) {
        state.available.forEachIndexed { index, region ->
            if (index > 0) RowDivider()
            NjRow(
                title = region.name,
                end = Formatter.formatShortFileSize(context, region.bytes),
                lead = { NjRowLead(icon = "map") },
                actions = listOf(NjRowAction(label = addLabel, onClick = { onAdd(region.id) })),
            )
        }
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
