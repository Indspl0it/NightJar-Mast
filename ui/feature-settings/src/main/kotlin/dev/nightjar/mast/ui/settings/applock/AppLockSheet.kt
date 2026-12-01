package dev.nightjar.mast.ui.settings.applock

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.settings.R
import dev.nightjar.mast.ui.settings.home.SettingsSheetContribution
import dev.nightjar.mast.ui.settings.home.SwitchRow
import dev.nightjar.mast.ui.settings.home.SettingsSheetKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/** How long NightJar may stay in the background before it locks again. The order is the order on the sheet. */
enum class AppLockDelay {
    AT_ONCE,
    ONE_MINUTE,
    FIVE_MINUTES,
}

/**
 * The app lock of the store module. The app binds it; without it the "App lock" row says "Not
 * available yet".
 */
interface AppLockControl {
    /** True when the lock is on. Emits the stored value, then every change. */
    val enabled: Flow<Boolean>

    /** The relock delay. Emits the stored value, then every change. */
    val relockDelay: Flow<AppLockDelay>

    /** Turns the lock on. The app stays open for this session. */
    suspend fun enable()

    /** Turns the lock off after a fresh authentication. Returns false when the user did not confirm. */
    suspend fun disable(): Boolean

    suspend fun setRelockDelay(delay: AppLockDelay)
}

/**
 * The state of the app lock sheet.
 *
 * @property busy true while a change runs: the switch does not take a second tap.
 * @property offRefused true after a turn-off that the user did not confirm. The lock stays on.
 */
data class AppLockUiState(
    val loading: Boolean = true,
    val enabled: Boolean = false,
    val delay: AppLockDelay = AppLockDelay.ONE_MINUTE,
    val busy: Boolean = false,
    val offRefused: Boolean = false,
)

/** The app lock sheet: the switch and the relock delay. */
@HiltViewModel
class AppLockSheetViewModel internal constructor(private val control: AppLockControl?) : ViewModel() {

    @Inject
    constructor(control: Optional<AppLockControl>) : this(control.orElse(null))

    private val busy = MutableStateFlow(false)
    private val offRefused = MutableStateFlow(false)

    val uiState: StateFlow<AppLockUiState> = combine(
        safe(control?.enabled, false),
        safe(control?.relockDelay, AppLockDelay.ONE_MINUTE),
        busy,
        offRefused,
    ) { on, delay, running, refused ->
        AppLockUiState(loading = false, enabled = on, delay = delay, busy = running, offRefused = refused && on)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), AppLockUiState())

    /** Turns the lock on or off. Turning it off asks for a fresh authentication. */
    fun setEnabled(on: Boolean) {
        val lock = control ?: return
        if (busy.value) return
        busy.value = true
        offRefused.value = false
        viewModelScope.launch {
            try {
                if (on) {
                    lock.enable()
                } else {
                    offRefused.value = !lock.disable()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The stored value did not change, and the switch shows it.
                offRefused.value = !on
            } finally {
                busy.value = false
            }
        }
    }

    fun setDelay(delay: AppLockDelay) {
        val lock = control ?: return
        viewModelScope.launch {
            try {
                lock.setRelockDelay(delay)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The stored delay did not change, and the segments show it.
            }
        }
    }

    private fun <T> safe(flow: Flow<T>?, fallback: T): Flow<T> = (flow ?: flowOf(fallback)).catch { e ->
        if (e is CancellationException) throw e
        emit(fallback)
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
    }
}

/** The "App lock" sheet of the Settings screen. */
internal class AppLockSheetContribution(
    private val context: Context,
    control: AppLockControl,
) : SettingsSheetContribution {
    override val key: SettingsSheetKey = SettingsSheetKey.APP_LOCK

    override val summary: Flow<String?> = combine(control.enabled, control.relockDelay) { on, delay ->

        context.getString(summaryOf(on, delay)) as String?
    }.catch { e ->
        if (e is CancellationException) throw e
        emit(null)
    }

    @Composable
    override fun Content(onClose: () -> Unit) {
        val viewModel: AppLockSheetViewModel = hiltViewModel()
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        AppLockSheet(state = state, onClose = onClose, onEnabled = viewModel::setEnabled, onDelay = viewModel::setDelay)
    }

    internal companion object {
        /** The row summary of the lock state. */
        fun summaryOf(on: Boolean, delay: AppLockDelay): Int = when {
            !on -> R.string.settings_app_lock_off
            delay == AppLockDelay.AT_ONCE -> R.string.settings_app_lock_on_at_once
            delay == AppLockDelay.ONE_MINUTE -> R.string.settings_app_lock_on_one_minute
            else -> R.string.settings_app_lock_on_five_minutes
        }
    }
}

/** The app lock sheet without a view model, for tests. */
@Composable
fun AppLockSheet(
    state: AppLockUiState,
    onClose: () -> Unit,
    onEnabled: (Boolean) -> Unit,
    onDelay: (AppLockDelay) -> Unit,
    coverOpen: Boolean = false,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    var showCover by rememberSaveable { mutableStateOf(coverOpen) }
    if (showCover) {
        AppLockCoverPreview(onClose = { showCover = false })
        return
    }
    NjSheetScaffold(paneTitle = stringResource(R.string.settings_app_lock), onDismiss = onClose) {
        Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
            NjSheetTitle(
                title = stringResource(R.string.settings_app_lock),
                effect = stringResource(R.string.settings_app_lock_body),
            )
            val canToggle = !state.loading && !state.busy
            NjCard(flush = true, raised = true) {
                SwitchRow(
                    icon = "lock",
                    title = stringResource(R.string.settings_app_lock_switch),
                    sub = stringResource(R.string.settings_app_lock_switch_sub),
                    checked = state.enabled,
                    enabled = canToggle,
                    onChange = onEnabled,
                )
            }
            if (state.offRefused) {
                Text(
                    stringResource(R.string.settings_app_lock_off_refused),
                    style = type.rowSub,
                    color = colors.text2,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            if (state.enabled) {
                NjSectionLabel(title = stringResource(R.string.settings_app_lock_delay_title))
                NjSegmented(
                    segments = AppLockDelay.entries.map { NjSegment(label = delayLabel(it)) },
                    selectedIndex = AppLockDelay.entries.indexOf(state.delay),
                    onSelect = { index -> AppLockDelay.entries.getOrNull(index)?.let(onDelay) },
                )
            }
            Text(
                text = stringResource(R.string.settings_app_lock_fact_recents),
                style = type.rowSub,
                color = colors.text2,
            )
            NjCard(flush = true, raised = true) {
                NjRow(
                    title = stringResource(R.string.settings_app_lock_cover_title),
                    sub = stringResource(R.string.settings_app_lock_cover_sub),
                    lead = { NjRowLead(icon = "lock") },
                    showChevron = true,
                    onClick = { showCover = true },
                )
            }
            NjButton(
                text = stringResource(R.string.settings_data_close),
                onClick = onClose,
                style = NjButtonStyle.Primary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * What the locked app shows: the lock mark, the name and the state. A tap anywhere closes the
 * preview. The real lock screen asks for the fingerprint or the screen lock.
 */
@Composable
private fun AppLockCoverPreview(onClose: () -> Unit) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
            .clickable(role = Role.Button, onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
            Box(
                modifier = Modifier.size(COVER_RING).background(colors.surface2, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                NjSymbol(name = "lock", contentDescription = null, color = colors.primary, size = COVER_ICON)
            }
            Text(stringResource(R.string.settings_app_lock_cover_name), style = type.cardTitle, color = colors.text1)
            Text(stringResource(R.string.settings_app_lock_cover_state), style = type.rowSub, color = colors.text2)
            Text(stringResource(R.string.settings_app_lock_cover_close), style = type.rowSub, color = colors.text3)
        }
    }
}

private val COVER_RING = 88.dp
private val COVER_ICON = 40.dp

@Composable
private fun delayLabel(delay: AppLockDelay): String = stringResource(
    when (delay) {
        AppLockDelay.AT_ONCE -> R.string.settings_app_lock_delay_at_once
        AppLockDelay.ONE_MINUTE -> R.string.settings_app_lock_delay_one_minute
        AppLockDelay.FIVE_MINUTES -> R.string.settings_app_lock_delay_five_minutes
    },
)

/** Adds the "App lock" sheet when the app binds the app lock. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class AppLockSheetModule {
    @BindsOptionalOf
    abstract fun appLockControl(): AppLockControl

    companion object {
        @Provides
        @ElementsIntoSet
        fun appLockSheet(
            @ApplicationContext context: Context,
            control: Optional<AppLockControl>,
        ): Set<SettingsSheetContribution> =
            control.map<Set<SettingsSheetContribution>> { setOf(AppLockSheetContribution(context, it)) }.orElse(emptySet())
    }
}
