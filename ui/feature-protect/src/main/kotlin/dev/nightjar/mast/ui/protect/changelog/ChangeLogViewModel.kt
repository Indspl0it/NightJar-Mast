package dev.nightjar.mast.ui.protect.changelog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeLog
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.ui.protect.home.vm.ProtectNotice
import dev.nightjar.mast.ui.protect.home.vm.restartNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/**
 * The state of the change log screen.
 *
 * @property loading True until the log or its absence is known.
 * @property available True when a journal read model is bound and gave the log. False means the log is not
 *   visible on this phone: that is neutral, not a fault.
 * @property entries The changes, newest first.
 * @property revertibleCount How many live changes Restore everything puts back.
 * @property keptLimit How many changes the log keeps at most.
 * @property titles The feature titles by feature ID, for the IDs that a descriptor names.
 * @property restartable The held entries that still wait for a modem restart: each is the newest entry of
 *   its feature and SIM. Each shows a Restart button.
 * @property restarting True while a modem restart that the user started runs.
 * @property notice The notice for the end of a restart, or null.
 */
data class ChangeLogUiState(
    val loading: Boolean = true,
    val available: Boolean = false,
    val entries: List<ChangeEntry> = emptyList(),
    val revertibleCount: Int = 0,
    val keptLimit: Int = ChangeLog.DEFAULT_KEPT_LIMIT,
    val titles: Map<String, StringRef> = emptyMap(),
    val restartable: Set<ChangeEntry> = emptySet(),
    val restarting: Boolean = false,
    val notice: ProtectNotice? = null,
) {
    /** The number of changes that the user made. */
    val byYouCount: Int get() = entries.count { it.source == dev.nightjar.mast.core.api.read.ChangeSource.YOU }
}

/**
 * The held entries of [entries] (newest first) that still wait for a modem restart. An entry counts only
 * when it is the newest entry of its feature and SIM: a later entry of the same setting replaced it, so an
 * older held entry never shows a Restart button.
 */
internal fun restartableEntries(entries: List<ChangeEntry>): Set<ChangeEntry> {
    val seen = HashSet<Pair<String, Int?>>()
    val out = LinkedHashSet<ChangeEntry>()
    for (entry in entries) {
        val first = seen.add(entry.featureId to entry.sim?.index)
        if (first && entry.outcome == ChangeOutcome.HELD && entry.heldReason == HeldReason.NEEDS_MODEM_RESTART) {
            out += entry
        }
    }
    return out
}

/**
 * The change log model. It reads the log from the journal read model and the titles from the feature
 * descriptors. Restore everything has its own sheet. A held entry that waits for a modem restart has a
 * Restart button: it runs the restart at once, and the restart itself skips during a call and says so.
 */
@HiltViewModel
class ChangeLogViewModel internal constructor(
    journal: JournalReadModel?,
    descriptorSource: FeatureDescriptorSource?,
    private val restarts: RestartActions? = null,
) : ViewModel() {

    @Inject
    internal constructor(
        journal: Optional<JournalReadModel>,
        descriptorSource: Optional<FeatureDescriptorSource>,
        restarts: Optional<RestartActions>,
    ) : this(journal.orElse(null), descriptorSource.orElse(null), restarts.orElse(null))

    private val local = MutableStateFlow(Local())

    /** The log. Null while it loads. A source that fails gives an empty log marked unavailable. */
    private val logs: Flow<LogResult> = journal?.changeLog(ChangeLog.DEFAULT_KEPT_LIMIT)
        ?.map<ChangeLog, LogResult> { LogResult.Value(it) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "change log not readable: ${error.javaClass.simpleName}")
            emit(LogResult.Missing)
        }
        ?.onStart { emit(LogResult.Loading) }
        ?: flowOf(LogResult.Missing)

    private val titles: Flow<Map<String, StringRef>> = flow {
        val map = try {
            descriptorSource?.descriptors().orEmpty().associate { it.id to it.title }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            NjLog.w(TAG, "feature titles not readable: ${error.javaClass.simpleName}")
            emptyMap()
        }
        emit(map)
    }.onStart { emit(emptyMap()) }

    /** The single screen state. */
    val uiState: StateFlow<ChangeLogUiState> = combine(logs, titles, local) { result, names, local ->
        when (result) {
            LogResult.Loading -> ChangeLogUiState(loading = true, titles = names)
            LogResult.Missing -> ChangeLogUiState(loading = false, available = false, titles = names)
            is LogResult.Value -> ChangeLogUiState(
                loading = false,
                available = true,
                entries = result.log.entries,
                revertibleCount = result.log.revertibleCount,
                keptLimit = result.log.keptLimit,
                titles = names,
                restartable = restartableEntries(result.log.entries),
            )
        }.copy(restarting = local.restarting, notice = local.notice)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ChangeLogUiState())

    /**
     * The user tapped Restart on a held entry. It runs at once. A second tap while the restart runs does
     * nothing. Without restart actions the screen says that the action is not available.
     */
    fun onRestartModem() {
        val actions = restarts
        if (actions == null) {
            local.update { it.copy(notice = ProtectNotice.ACTION_NOT_AVAILABLE_YET) }
            return
        }
        var start = false
        local.update {
            start = !it.restarting
            if (start) it.copy(restarting = true) else it
        }
        if (!start) return
        viewModelScope.launch {
            val outcome = try {
                actions.restartModem()
            } catch (error: CancellationException) {
                local.update { it.copy(restarting = false) }
                throw error
            } catch (error: Exception) {
                NjLog.w(TAG, "modem restart threw: ${error.javaClass.simpleName}")
                RestartOutcome.FAILED
            }
            local.update { it.copy(restarting = false, notice = restartNotice(outcome)) }
        }
    }

    /** The screen showed the notice. */
    fun onNoticeShown() {
        local.update { it.copy(notice = null) }
    }

    private data class Local(val restarting: Boolean = false, val notice: ProtectNotice? = null)

    private sealed interface LogResult {
        data object Loading : LogResult

        data object Missing : LogResult

        data class Value(val log: ChangeLog) : LogResult
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val TAG: String = "NjChangeLog"
    }
}
