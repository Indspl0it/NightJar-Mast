package dev.nightjar.mast.app.shell

import dev.nightjar.mast.core.api.model.detection.AlertLayer
import dev.nightjar.mast.core.api.model.detection.layer
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn

/**
 * The state of the shell around the screens.
 *
 * @property unread The alerts (verdict Suspicious or Threat) that the user has not reviewed, or null when the count is not
 *   known (no incident reader, or the reader failed). The badge shows only a known count above 0.
 * @property firstRunDone Whether the first run is finished, or null until the flag is read. The
 *   first run shows over the Status tab, and the bottom bar stays hidden until it ends.
 * @property monitoring How well NightJar sees now, or null when it is not known (no health source,
 *   or the source failed). The strip on the tabs other than Status shows only for a known state
 *   that is not live. A state that is not known shows no strip: unknown is never a fault.
 */
internal data class ShellUiState(
    val unread: Int? = null,
    val firstRunDone: Boolean? = null,
    val monitoring: MonitoringState? = null,
)

/**
 * The model of the shell: the unread badge and the first run flag.
 *
 * The incident source is a supplier that is called only on [sourceDispatcher], never on the
 * calling thread: getting a reader can build the database. A supplier that throws counts as a
 * missing source, so the shell shows no badge. Until the data arrives the badge is not shown.
 *
 * [ShellViewModel] owns one model, so the state survives a rotation.
 */
internal class ShellModel(
    private val incidents: () -> IncidentReader?,
    private val health: () -> HealthFeed?,
    private val firstRunDone: Flow<Boolean>,
    scope: CoroutineScope,
    private val sourceDispatcher: CoroutineDispatcher,
) {
    /** A model over a source that exists already (tests and previews). */
    constructor(
        incidents: IncidentReader?,
        scope: CoroutineScope,
        firstRunDone: Flow<Boolean> = emptyFlow(),
        health: HealthFeed? = null,
    ) : this({ incidents }, { health }, firstRunDone, scope, Dispatchers.Unconfined)

    /** The shell state. */
    val uiState: StateFlow<ShellUiState> = combine(unreadCounts(), firstRunFlags(), monitoringStates()) { unread, done, monitoring ->
        ShellUiState(unread = unread, firstRunDone = done, monitoring = monitoring)
    }.stateIn(scope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ShellUiState())

    private fun firstRunFlags(): Flow<Boolean?> = firstRunDone
        .map<Boolean, Boolean?> { it }
        .onStart { emit(null) }
        .catch { emit(null) }

    private fun unreadCounts(): Flow<Int?> = flow {
        val reader = incidents()
        if (reader == null) {
            emit(null)
            return@flow
        }
        emitAll(reader.recent(ReadLimits.MAX_ITEMS).map<_, Int?> { list -> list.count { !it.reviewed && it.verdict.layer == AlertLayer.ALERT } })
    }
        .onStart { emit(null) }
        .catch { emit(null) }
        .flowOn(sourceDispatcher)

    private fun monitoringStates(): Flow<MonitoringState?> = flow {
        val feed = health()
        if (feed == null) {
            emit(null)
            return@flow
        }
        emitAll(feed.health().map<_, MonitoringState?> { it.monitoring })
    }
        .onStart { emit(null) }
        .catch { error ->
            NjLog.w(TAG, "The shell could not read the monitoring state.", error)
            emit(null)
        }
        .distinctUntilChanged()
        .flowOn(sourceDispatcher)

    private companion object {
        const val TAG = "NightJarShell"
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
