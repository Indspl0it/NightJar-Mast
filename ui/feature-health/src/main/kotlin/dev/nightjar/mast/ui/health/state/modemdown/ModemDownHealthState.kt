package dev.nightjar.mast.ui.health.state.modemdown

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.BridgeControl
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.core.api.service.dispatch.DefaultDispatcher
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.health.R
import java.util.Optional
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** The state of the modem message table (the decoding database) for this modem build. */
enum class ModemTableState {
    /** The table matches the modem build. */
    MATCHED,

    /** The modem was updated and no table matches. Decoding is paused. */
    MISMATCHED,

    /** No table matches, and the device profile allows NightJar to extract one from this modem. */
    EXTRACTABLE,

    /** Not known. */
    UNKNOWN,
}

/**
 * The modem table state and its extraction. Extraction only reads the modem firmware. The app binds
 * it when the bridge offers the extraction; without a binding the extraction does not show.
 */
interface ModemTableSource {
    /** The current state. Emits on each change. */
    val table: Flow<ModemTableState>

    /** Extracts the table from this phone's modem. Only valid in [ModemTableState.EXTRACTABLE]. */
    suspend fun extractFromModem()
}

/** What the Health modem banner shows. */
sealed interface ModemDownView {
    /** The bridge or the modem data source is down, and nothing else runs. */
    data object NotWatching : ModemDownView

    /** The bridge or the modem data source is down, but other parts (Android signals) still run. */
    data object LinkStopped : ModemDownView

    /** The modem was updated and decoding is paused. [canExtract] offers the extraction. */
    data class TableMismatch(val canExtract: Boolean) : ModemDownView
}

/** The rules of the Health modem banner. */
object ModemDownHealthRules {
    /**
     * The banner for [health] and [table], or null when the modem can be read. "Not monitored" shows
     * only while a part that should run has stopped (the bridge or the modem data is off). A part
     * that is not available on this phone (no DIAG, or no root) is a limit: the modem data row says
     * it, "Restart monitoring" cannot help, and the no-root banner covers a missing root. The banner
     * agrees with the monitoring word: "Not monitored" while the monitoring state is blind (nothing
     * runs), "Monitoring limited" while it is limited (other parts still run), and no banner while it
     * is starting (a bridge that still connects). Both stopped cases offer "Restart monitoring".
     */
    fun view(health: HealthStatus?, table: ModemTableState): ModemDownView? = when {
        health != null && partStopped(health) && health.monitoring == MonitoringState.BLIND ->
            ModemDownView.NotWatching
        health != null && partStopped(health) && health.monitoring == MonitoringState.DEGRADED ->
            ModemDownView.LinkStopped
        table == ModemTableState.MISMATCHED -> ModemDownView.TableMismatch(canExtract = false)
        table == ModemTableState.EXTRACTABLE -> ModemDownView.TableMismatch(canExtract = true)
        else -> null
    }

    private fun partStopped(health: HealthStatus): Boolean =
        health.bridge == SourceState.OFF || health.modemData == SourceState.OFF
}

/**
 * The fix actions of the Monitoring screen: restart monitoring (restart the bridge), restart the
 * modem, and "Extract from this phone's modem" (read the modem firmware). They issue no enforcement
 * change. A modem restart is a restart for the power user, with no writer and no journal.
 *
 * One holder per process with its own process scope, so an action that runs goes on to its end when
 * the user leaves the screen, and a banner made again on the next visit shows it as busy. One
 * action runs at a time: a tap while one runs does nothing. A failure is logged once and leaves the
 * banner in place, so the user can tap again.
 *
 * @param scope the process scope of the actions, on an injected dispatcher; a test passes its own.
 */
class ModemDownActions(
    private val bridge: BridgeControl?,
    private val tables: ModemTableSource?,
    private val scope: CoroutineScope,
    private val restarts: RestartActions? = null,
) {
    private val running = MutableStateFlow(false)

    private val modemOutcome = MutableStateFlow<RestartOutcome?>(null)

    /** How the last modem restart ended, or null when none ran in this process. */
    val lastModemRestart: StateFlow<RestartOutcome?> = modemOutcome.asStateFlow()

    /** True while an action runs. */
    val busy: StateFlow<Boolean> = running.asStateFlow()

    /** True when the bridge control is there, so "Restart monitoring" can show. */
    val canRestart: Boolean get() = bridge != null

    /** True when the restart actions are there, so "Restart modem" can show. */
    val canRestartModem: Boolean get() = restarts != null

    /** True when the modem table source is there, so the extraction can show. */
    val canExtract: Boolean get() = tables != null

    /** Starts the bridge restart (a tap). */
    fun restart() {
        restartJob()
    }

    /** Starts the modem restart (a tap). */
    fun restartModem() {
        restartModemJob()
    }

    /** Starts the modem table extraction (a tap). */
    fun extract() {
        extractJob()
    }

    /** Starts the bridge restart. Returns null when another action runs or no bridge control is there. */
    fun restartJob(): Job? = bridge?.let { control -> launchOnce("restart") { control.restart() } }

    /**
     * Starts the modem restart. Returns null when another action runs or no restart actions are there.
     * The outcome goes to [lastModemRestart], so the screen can say why nothing happened (a call is active).
     */
    fun restartModemJob(): Job? = restarts?.let { actions ->
        launchOnce("restart modem") {
            modemOutcome.value = null
            modemOutcome.value = actions.restartModem()
        }
    }

    /** Starts the modem table extraction. Returns null when another action runs or no source is there. */
    fun extractJob(): Job? = tables?.let { source -> launchOnce("extract") { source.extractFromModem() } }

    private fun launchOnce(name: String, block: suspend () -> Unit): Job? {
        // One atomic step: only an idle holder starts an action.
        if (!running.compareAndSet(expect = false, update = true)) return null
        return scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // The health feed still reports the state, so the banner stays and the user can tap again.
                NjLog.w(TAG, "The modem banner action $name failed (${e.javaClass.simpleName}).")
            } finally {
                running.value = false
            }
        }
    }

    private companion object {
        const val TAG: String = "NightJarHealth"
    }
}

/**
 * The Health banner "Not monitored" with "Restart monitoring", or the paused-decoding reason with
 * "Extract from this phone's modem". The actions run in [actions], outside the composable, so
 * leaving the screen does not cancel them.
 */
class ModemDownHealthBannerProvider(
    feed: HealthFeed?,
    private val actions: ModemDownActions,
    tables: ModemTableSource?,
) : StateSlotProvider {

    override val id: String = "modem_down"
    override val slot: StateSlotKey = StateSlotKey.HEALTH_BANNER
    override val priority: Int = PRIORITY

    // The Problems block of the Monitoring screen shows a stopped bridge or modem link with its own
    // Restart action. This banner keeps only the paused-decoding reason and its extraction.
    private val view: Flow<ModemDownView?> = combine(
        (feed?.health() ?: flowOf(null)).safe(null),
        (tables?.table ?: flowOf(ModemTableState.UNKNOWN)).safe(ModemTableState.UNKNOWN),
    ) { health, table -> ModemDownHealthRules.view(health, table) }
        .map { view -> view.takeIf { it is ModemDownView.TableMismatch } }
        .distinctUntilChanged()

    override val visible: Flow<Boolean> = view.map { it != null }

    /** Restarts the bridge and waits for the end. A failure leaves the banner in place. */
    suspend fun restart() {
        actions.restartJob()?.join()
    }

    /** Extracts the modem table and waits for the end. A failure leaves the banner in place. */
    suspend fun extract() {
        actions.extractJob()?.join()
    }

    @Composable
    override fun Content() {
        val current by view.collectAsStateWithLifecycle(initialValue = null)
        val busy by actions.busy.collectAsStateWithLifecycle()
        current?.let { shown ->
            ModemDownHealthCard(
                view = shown,
                busy = busy,
                onRestart = if (actions.canRestart) actions::restart else null,
                onExtract = if (actions.canExtract) actions::extract else null,
            )
        }
    }

    private fun <T> Flow<T>.safe(onError: T): Flow<T> = catch { e ->
        if (e is CancellationException) throw e
        emit(onError)
    }

    companion object {
        /** Below the no-root banner. */
        const val PRIORITY: Int = 500
    }
}

/**
 * The banner card. An action is null when its source is not there: the button then hides.
 */
@Composable
fun ModemDownHealthCard(
    view: ModemDownView,
    busy: Boolean,
    onRestart: (() -> Unit)?,
    onExtract: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val spacing = NjMastTheme.spacing
    NjCard(modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
            when (view) {
                ModemDownView.NotWatching -> {
                    NjRow(
                        title = stringResource(R.string.state_modemdown_health_title),
                        sub = stringResource(R.string.state_modemdown_health_sub),
                        lead = { Lead() },
                    )
                    if (onRestart != null) {
                        Action(stringResource(R.string.state_modemdown_restart), busy, onRestart)
                    }
                }
                ModemDownView.LinkStopped -> {
                    NjRow(
                        title = stringResource(R.string.state_modemdown_health_limited_title),
                        sub = stringResource(R.string.state_modemdown_health_limited_sub),
                        lead = { Lead() },
                    )
                    if (onRestart != null) {
                        Action(stringResource(R.string.state_modemdown_restart), busy, onRestart)
                    }
                }
                is ModemDownView.TableMismatch -> {
                    NjRow(
                        title = stringResource(R.string.state_modemdown_health_title),
                        sub = stringResource(R.string.state_modemdown_table),
                        lead = { Lead() },
                    )
                    if (view.canExtract && onExtract != null) {
                        Action(stringResource(R.string.state_modemdown_extract), busy, onExtract)
                    }
                }
            }
        }
    }
}

@Composable
private fun Lead() {
    NjSymbol(name = "signal_cellular_off", contentDescription = null, color = NjMastTheme.colors.text2)
}

@Composable
private fun Action(text: String, busy: Boolean, onClick: () -> Unit) {
    NjButton(
        text = text,
        onClick = onClick,
        style = NjButtonStyle.Tonal,
        enabled = !busy,
        modifier = Modifier.padding(horizontal = NjMastTheme.spacing.m),
    )
}

/** Adds the modem banner to the Health screen. */
@Module
@InstallIn(SingletonComponent::class)
object ModemDownHealthModule {
    /** One actions holder per process, so a running action outlives the screen and each banner sees it. */
    @Provides
    @Singleton
    fun actions(
        bridge: Optional<BridgeControl>,
        tables: Optional<ModemTableSource>,
        restarts: Optional<RestartActions>,
        @DefaultDispatcher dispatcher: CoroutineDispatcher,
    ): ModemDownActions = ModemDownActions(
        bridge.orElse(null),
        tables.orElse(null),
        CoroutineScope(SupervisorJob() + dispatcher),
        restarts.orElse(null),
    )

    @Provides
    @IntoSet
    fun banner(
        feed: Optional<HealthFeed>,
        actions: ModemDownActions,
        tables: Optional<ModemTableSource>,
    ): StateSlotProvider = ModemDownHealthBannerProvider(feed.orElse(null), actions, tables.orElse(null))
}

/** Declares the optional bridge control, restart actions and modem table source. */
@Module
@InstallIn(SingletonComponent::class)
interface ModemDownHealthInputs {
    @BindsOptionalOf
    fun bridgeControl(): BridgeControl

    @BindsOptionalOf
    fun restartActions(): RestartActions

    @BindsOptionalOf
    fun modemTableSource(): ModemTableSource
}
