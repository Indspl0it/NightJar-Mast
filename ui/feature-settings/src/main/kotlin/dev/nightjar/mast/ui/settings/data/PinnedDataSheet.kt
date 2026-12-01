package dev.nightjar.mast.ui.settings.data

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Optional
import javax.inject.Inject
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * One pinned window: raw modem data that retention keeps until the user frees it.
 *
 * @property id The pin id, for [PinnedDataSource.release].
 * @property fromMs The window start, milliseconds since the Unix epoch.
 * @property toMs The window end. Never before [fromMs].
 * @property incident True when an incident pinned the window, false when the user did.
 */
data class PinnedItem(val id: Long, val fromMs: Long, val toMs: Long, val incident: Boolean) {
    init {
        require(toMs >= fromMs) { "A pinned window cannot end before it starts: $fromMs..$toMs" }
    }
}

/**
 * The pinned data on this phone.
 *
 * @property items The pinned windows, newest first.
 * @property bytes The disk space the pinned data holds, or null when it is not known.
 * @property overLimit True when the pinned data is above the limit. NightJar never deletes it by itself.
 */
data class PinnedData(val items: List<PinnedItem>, val bytes: Long?, val overLimit: Boolean) {
    init {
        require(bytes == null || bytes >= 0) { "Pinned data cannot have a negative size: $bytes" }
    }
}

/**
 * Pinned data and its release. The app binds it to the store pins and the recorder storage. Without
 * a binding the sheet says the pinned data is not available.
 */
interface PinnedDataSource {
    /** The pinned data, then every change. */
    val data: Flow<PinnedData>

    /** Frees the pin [id]. Returns false when the pin is gone or the store failed. */
    suspend fun release(id: Long): Boolean

    /** Frees every pin. Returns false when any pin stayed. */
    suspend fun releaseAll(): Boolean
}

/**
 * The state of the pinned data sheet.
 *
 * @property available False when this build has no [PinnedDataSource].
 * @property busy True while a release runs.
 * @property failed True after a release that did not free all it should. The next release clears it.
 */
data class PinnedDataUiState(
    val loading: Boolean = true,
    val available: Boolean = true,
    val data: PinnedData? = null,
    val busy: Boolean = false,
    val failed: Boolean = false,
)

/** The pinned data sheet: size, the pinned windows, free one or free all. */
@HiltViewModel
class PinnedDataViewModel @Inject constructor(
    source: Optional<PinnedDataSource>,
) : ViewModel() {
    private val source: PinnedDataSource? = source.orElse(null)
    private val local = MutableStateFlow(PinnedDataUiState())

    private val data: Flow<PinnedData?> = this.source?.data
        ?.map<PinnedData, PinnedData?> { it }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(null)
        }
        ?: flowOf(null)

    val uiState: StateFlow<PinnedDataUiState> = combine(data, local) { pinned, state ->
        state.copy(loading = false, available = this.source != null, data = pinned)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), PinnedDataUiState())

    /** Frees one pinned window. */
    fun release(id: Long) {
        val target = source ?: return
        if (local.value.busy) return
        launchRelease { target.release(id) }
    }

    /** Frees every pinned window at once. */
    fun releaseAll() {
        val target = source ?: return
        if (local.value.busy) return
        launchRelease { target.releaseAll() }
    }

    private fun launchRelease(action: suspend () -> Boolean) {
        local.update { it.copy(busy = true, failed = false) }
        viewModelScope.launch {
            val ok = try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            local.update { it.copy(busy = false, failed = !ok) }
        }
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
    }
}

/** The "Pinned data" sheet of the Settings screen. */
internal class PinnedDataSheetContribution @Inject constructor() : SettingsSheetContribution {
    override val key: SettingsSheetKey = SettingsSheetKey.PINNED_DATA

    /** The row keeps its fixed second line. */
    override val summary: Flow<String?> = flowOf(null)

    @Composable
    override fun Content(onClose: () -> Unit) {
        val viewModel: PinnedDataViewModel = hiltViewModel()
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        PinnedDataSheet(
            state = state,
            onRelease = viewModel::release,
            onReleaseAll = viewModel::releaseAll,
            onClose = onClose,
        )
    }
}

/** The pinned data sheet without a view model, for tests. */
@Composable
fun PinnedDataSheet(
    state: PinnedDataUiState,
    onRelease: (Long) -> Unit,
    onReleaseAll: () -> Unit,
    onClose: () -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val context = LocalContext.current
    NjSheetScaffold(paneTitle = stringResource(R.string.settings_data_pinned_title), onDismiss = onClose) {
        Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
            NjSheetTitle(
                title = stringResource(R.string.settings_data_pinned_title),
                effect = stringResource(R.string.settings_data_pinned_body),
            )
            val data = state.data
            when {
                state.loading -> Text(
                    stringResource(R.string.settings_loading),
                    style = type.rowSub,
                    color = colors.text3,
                )
                !state.available -> Text(
                    stringResource(R.string.settings_data_not_available),
                    style = type.rowSub,
                    color = colors.text3,
                )
                data == null -> Text(
                    stringResource(R.string.settings_data_unknown),
                    style = type.rowSub,
                    color = colors.text3,
                )
                else -> {
                    NjCard(raised = true) {
                        Text(
                            text = data.bytes?.let { Formatter.formatShortFileSize(context, it) }
                                ?: stringResource(R.string.settings_data_unknown),
                            style = type.bigNumber,
                            color = colors.text1,
                        )
                        Text(
                            stringResource(R.string.settings_data_pinned_held, data.items.size),
                            style = type.rowSub,
                            color = colors.text2,
                        )
                    }
                    if (data.overLimit) {
                        Text(
                            stringResource(R.string.settings_data_pinned_over),
                            style = type.body,
                            color = colors.text1,
                        )
                    }
                    NjSectionLabel(title = stringResource(R.string.settings_data_pinned_list))
                    if (data.items.isEmpty()) {
                        Text(
                            stringResource(R.string.settings_data_pinned_none),
                            style = type.rowSub,
                            color = colors.text3,
                        )
                    } else {
                        NjCard(flush = true, raised = true) {
                            data.items.forEachIndexed { index, item ->
                                if (index > 0) RowDivider()
                                NjRow(
                                    title = formatRange(item, zone),
                                    sub = stringResource(
                                        if (item.incident) R.string.settings_data_pinned_by_incident else R.string.settings_data_pinned_by_you,
                                    ),
                                    lead = { NjRowLead(icon = "history") },
                                    actions = listOf(
                                        NjRowAction(
                                            label = stringResource(R.string.settings_data_pinned_free),
                                            onClick = { if (!state.busy) onRelease(item.id) },
                                        ),
                                    ),
                                )
                            }
                        }
                        NjButton(
                            text = stringResource(R.string.settings_data_pinned_free_all),
                            onClick = onReleaseAll,
                            enabled = !state.busy,
                            style = NjButtonStyle.Tonal,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (state.failed) {
                        Text(
                            stringResource(R.string.settings_data_pinned_failed),
                            style = type.body,
                            color = colors.text1,
                        )
                    }
                }
            }
            NjButton(
                text = stringResource(R.string.settings_data_done),
                onClick = onClose,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun formatRange(item: PinnedItem, zone: ZoneId): String =
    runCatching {
        val formatter = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.getDefault()).withZone(zone)
        "${formatter.format(Instant.ofEpochMilli(item.fromMs))} - ${formatter.format(Instant.ofEpochMilli(item.toMs))}"
    }.getOrDefault("")
