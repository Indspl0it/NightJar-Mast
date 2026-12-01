package dev.nightjar.mast.ui.settings.data

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowAction
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.settings.R
import dev.nightjar.mast.ui.settings.home.SettingsSheetContribution
import dev.nightjar.mast.ui.settings.home.SettingsSheetKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Optional
import javax.inject.Inject

/** Where the wipe is. */
sealed interface WipeStep {
    data object Idle : WipeStep

    data object Running : WipeStep

    data class Finished(val result: WipeResult) : WipeStep
}

/**
 * The state of the history sheet.
 *
 * @property sizeBytes the disk space of the stored history, or null when it is not known.
 */
data class HistorySheetUiState(
    val loading: Boolean = true,
    val retention: RetentionChoice = RetentionChoice.DEFAULT,
    val wipeAvailable: Boolean = false,
    val wipe: WipeStep = WipeStep.Idle,
    val sizeBytes: Long? = null,
    val detail: HistoryStorageDetail? = null,
)

/** The history sheet: the retention choice, the storage size and the wipe, at once. */
@HiltViewModel
class HistorySheetViewModel @Inject constructor(
    private val preferences: DataPreferences,
    private val wiper: HistoryWiper,
    storageSize: Optional<HistoryStorageSize> = Optional.empty(),
    breakdown: Optional<HistoryStorageBreakdown> = Optional.empty(),
) : ViewModel() {
    private val wipe = MutableStateFlow<WipeStep>(WipeStep.Idle)
    private val storageSize: HistoryStorageSize? = storageSize.orElse(null)
    private val breakdown: HistoryStorageBreakdown? = breakdown.orElse(null)
    private val size = MutableStateFlow<Long?>(null)
    private val detail = MutableStateFlow<HistoryStorageDetail?>(null)

    val uiState: StateFlow<HistorySheetUiState> = combine(
        preferences.prefs.catch { error ->
            if (error is CancellationException) throw error
            emit(DataPrefs())
        },
        wipe,
        combine(size, detail) { bytes, parts -> bytes to parts },
    ) { prefs, step, (bytes, parts) ->
        HistorySheetUiState(
            loading = false,
            retention = prefs.retention,
            wipeAvailable = wiper.available,
            wipe = step,
            sizeBytes = bytes,
            detail = parts,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), HistorySheetUiState())

    init {
        refreshSize()
    }

    /** Reads the storage size again. A size that cannot be read is unknown, never 0. */
    private fun refreshSize() {
        val source = storageSize
        val parts = breakdown
        if (source != null) {
            viewModelScope.launch {
                size.value = try {
                    source.bytes()?.takeIf { it >= 0 }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
            }
        }
        if (parts != null) {
            viewModelScope.launch {
                detail.value = try {
                    parts.detail()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    fun setRetention(choice: RetentionChoice) {
        viewModelScope.launch { preferences.setRetention(choice) }
    }

    /** Removes the history at once. Does nothing while a wipe runs or when this build has no store. */
    fun wipeNow() {
        if (!wiper.available) return
        if (wipe.value == WipeStep.Running) return
        wipe.value = WipeStep.Running
        viewModelScope.launch {
            val result = try {
                wiper.wipe()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                WipeResult.Partial(0)
            }
            wipe.value = WipeStep.Finished(result)
            refreshSize()
        }
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
    }
}

/** The "Keep history" sheet of the Settings screen. */
internal class HistorySheetContribution @Inject constructor(
    @ApplicationContext private val context: Context,
    preferences: DataPreferences,
) : SettingsSheetContribution {
    override val key: SettingsSheetKey = SettingsSheetKey.HISTORY

    override val summary: Flow<String?> = preferences.prefs.map { prefs ->
        context.resources.getQuantityString(R.plurals.settings_data_retention_short, prefs.retention.days, prefs.retention.days)
    }

    @Composable
    override fun Content(onClose: () -> Unit) {
        val viewModel: HistorySheetViewModel = hiltViewModel()
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        HistorySheet(
            state = state,
            onClose = onClose,
            onRetention = viewModel::setRetention,
            onWipe = viewModel::wipeNow,
        )
    }
}

/** The history sheet without a view model, for tests. [zone] formats the date of the oldest item. */
@Composable
fun HistorySheet(
    state: HistorySheetUiState,
    onClose: () -> Unit,
    onRetention: (RetentionChoice) -> Unit,
    onWipe: () -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val context = LocalContext.current
    NjSheetScaffold(paneTitle = stringResource(R.string.settings_data_history_title), onDismiss = onClose) {
        Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
            NjSheetTitle(
                title = stringResource(R.string.settings_data_history_title),
                effect = stringResource(R.string.settings_data_history_body),
            )
            NjSectionLabel(title = stringResource(R.string.settings_data_history_keep))
            NjSegmented(
                segments = RetentionChoice.entries.map { NjSegment(label = retentionLabel(it)) },
                selectedIndex = RetentionChoice.entries.indexOf(state.retention),
                onSelect = { index -> RetentionChoice.entries.getOrNull(index)?.let(onRetention) },
            )
            NjSectionLabel(
                title = stringResource(R.string.settings_data_history_on_phone),
                aside = state.detail?.sinceMs?.let {
                    stringResource(R.string.settings_data_history_since, sinceText(it, zone))
                },
            )
            val sizeBytes = state.sizeBytes
            Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
                Text(
                    text = if (sizeBytes != null) {
                        Formatter.formatShortFileSize(context, sizeBytes)
                    } else {
                        stringResource(R.string.settings_data_history_size_unknown)
                    },
                    style = if (sizeBytes != null) type.bigNumber else type.rowTitle,
                    color = colors.text1,
                )
                if (sizeBytes != null) {
                    Text(
                        text = stringResource(R.string.settings_data_history_database),
                        style = type.rowSub,
                        color = colors.text2,
                    )
                }
            }
            state.detail?.takeIf { it.parts.isNotEmpty() }?.let { StorageBreakdown(it.parts) }
            WipeControls(state, onWipe)
            NjButton(
                text = stringResource(R.string.settings_data_done),
                onClick = onClose,
                style = NjButtonStyle.Primary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** The stacked bar of the parts and the key under it. The bar shows each part as a share of the parts. */
@Composable
private fun StorageBreakdown(parts: List<StoragePart>) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val context = LocalContext.current
    val shades = listOf(1f, SHADE_2, SHADE_3, SHADE_4)
    val total = parts.sumOf { it.bytes }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        if (total > 0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(BAR_HEIGHT)
                    .clip(RoundedCornerShape(BAR_HEIGHT)),
                horizontalArrangement = Arrangement.spacedBy(BAR_GAP),
            ) {
                parts.forEachIndexed { index, part ->
                    if (part.bytes > 0) {
                        Box(
                            modifier = Modifier
                                .weight(part.bytes.toFloat())
                                .fillMaxHeight()
                                .background(colors.primary.copy(alpha = shades[index % shades.size])),
                        )
                    }
                }
            }
        }
        parts.forEachIndexed { index, part ->
            val count = part.count?.let { " · " + NumberFormat.getIntegerInstance().format(it) }.orEmpty()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
            ) {
                Box(
                    modifier = Modifier
                        .size(KEY_DOT)
                        .background(colors.primary.copy(alpha = shades[index % shades.size]), CircleShape),
                )
                Text(
                    text = storageKindLabel(part.kind) + count,
                    style = type.rowSub,
                    color = colors.text1,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = Formatter.formatShortFileSize(context, part.bytes),
                    style = type.rowSub,
                    color = colors.text2,
                )
            }
        }
    }
}

@Composable
private fun storageKindLabel(kind: StorageKind): String = stringResource(
    when (kind) {
        StorageKind.SIGNAL_SAMPLES -> R.string.settings_data_part_signal
        StorageKind.CELLS -> R.string.settings_data_part_cells
        StorageKind.EVENTS_AND_INCIDENTS -> R.string.settings_data_part_events
        StorageKind.CAPTURES -> R.string.settings_data_part_captures
    },
)

private fun sinceText(epochMs: Long, zone: ZoneId): String =
    DateTimeFormatter.ofPattern("EEE d MMM", Locale.getDefault()).withZone(zone).format(Instant.ofEpochMilli(epochMs))

private val BAR_HEIGHT = 12.dp
private val BAR_GAP = 2.dp
private val KEY_DOT = 10.dp
private const val SHADE_2 = 0.7f
private const val SHADE_3 = 0.45f
private const val SHADE_4 = 0.25f

@Composable
private fun WipeControls(
    state: HistorySheetUiState,
    onWipe: () -> Unit,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    if (!state.wipeAvailable) {
        Text(stringResource(R.string.settings_data_not_available), style = type.rowSub, color = colors.text3)
        return
    }
    when (val step = state.wipe) {
        WipeStep.Idle -> NjCard(flush = true, raised = true) {
            NjRow(
                title = stringResource(R.string.settings_data_wipe_title),
                sub = stringResource(R.string.settings_data_wipe_body),
                actions = listOf(
                    NjRowAction(
                        label = stringResource(R.string.settings_data_wipe_button),
                        onClick = onWipe,
                        icon = "delete",
                    ),
                ),
            )
        }
        WipeStep.Running -> Text(
            stringResource(R.string.settings_data_wipe_running),
            style = type.rowSub,
            color = colors.text2,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        is WipeStep.Finished -> Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
            Text(
                text = when (val result = step.result) {
                    is WipeResult.Done ->
                        pluralStringResource(R.plurals.settings_data_wipe_done, result.removed, result.removed)
                    is WipeResult.Partial ->
                        pluralStringResource(R.plurals.settings_data_wipe_partial, result.removed, result.removed)
                    WipeResult.NotAvailable -> stringResource(R.string.settings_data_not_available)
                },
                style = type.rowSub,
                color = colors.text2,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (step.result is WipeResult.Partial) {
                NjButton(
                    text = stringResource(R.string.settings_data_wipe_button),
                    onClick = onWipe,
                    style = NjButtonStyle.Tonal,
                    icon = "delete",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun retentionLabel(choice: RetentionChoice): String =
    pluralStringResource(R.plurals.settings_data_retention_short, choice.days, choice.days)
