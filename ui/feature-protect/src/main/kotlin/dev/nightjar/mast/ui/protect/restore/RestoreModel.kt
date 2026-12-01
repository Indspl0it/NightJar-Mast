package dev.nightjar.mast.ui.protect.restore

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.JournalReader
import dev.nightjar.mast.core.api.service.control.EnforcementControl
import dev.nightjar.mast.core.api.service.control.RestoreProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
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
import kotlinx.coroutines.withContext
import java.util.Optional
import javax.inject.Inject

/** How the read-back after a revert compares with the value from before the change. */
enum class ReadBack {
    /** The read-back equals the value from before the change. */
    MATCHES,

    /** The read-back differs from the value from before the change. */
    DIFFERS,

    /** No read-back was recorded. */
    NOT_READ,
}

/**
 * One change in the restore list or the result report.
 *
 * @property featureId The feature that made the change.
 * @property target The changed setting.
 * @property simIndex The SIM slot index, or null for the whole phone.
 * @property atMs The time of the change (commit) or of the revert.
 * @property readBack The read-back result, for reverted changes.
 */
data class RestoreItem(
    val featureId: String,
    val target: String,
    val simIndex: Int?,
    val atMs: Long,
    val readBack: ReadBack?,
)

/**
 * One setting in the review before the restore.
 *
 * @property featureId The feature that changed the setting.
 * @property target The changed item.
 * @property simIndex The SIM slot index, or null for the whole phone.
 * @property currentValue The value that NightJar left on the setting, or null when the change removed the item.
 * @property stockValue The value that the restore writes back, or null when the item did not exist before.
 * @property stockSaved False when no stock value is saved. The restore does not put such a setting back.
 * @property currentKey The feature value ("on", "off") that [currentValue] stands for, or null when the feature
 *   has no word for it.
 * @property stockKey The feature value that [stockValue] stands for, or null when the feature has no word for it.
 */
data class RestoreReviewItem(
    val featureId: String,
    val target: String,
    val simIndex: Int?,
    val currentValue: String?,
    val stockValue: String?,
    val stockSaved: Boolean,
    val currentKey: String? = null,
    val stockKey: String? = null,
)

/** The step of the restore flow. */
enum class RestoreStep {
    /** The sheet opened and reads the list of settings for the review. Nothing is restored. */
    IDLE,

    /** The review: the list of settings that a restore puts back. Only the Restore button starts the restore. */
    REVIEW,

    /** The user asked to restore, but no enforcement service is bound. Nothing changed. */
    NOT_AVAILABLE,

    /** The restore runs. [RestoreUiState.restoredCount] and [RestoreUiState.total] show the progress. */
    RESTORING,

    /** The restore ended. [RestoreUiState.failedCount] changes did not restore; the user can retry. */
    DONE,

    /** The restore stopped with an error before its end. The user can retry. */
    FAILED,
}

/**
 * The restore flow state.
 *
 * @property reverted The changes that an earlier restore undid, newest first, with read-back.
 * @property total The number of changes that the running or last restore reverts.
 * @property restoredCount The number of changes that the running or last restore reverted so far.
 * @property failedCount The number of changes whose revert failed or was refused.
 * @property review The settings that a restore puts back, for the [RestoreStep.REVIEW] step.
 * @property reviewKnown False when the journal could not be read, so the list is not known. The restore
 *   still runs and uses the bridge fallback.
 */
data class RestoreUiState(
    val review: List<RestoreReviewItem> = emptyList(),
    val reviewKnown: Boolean = true,
    val reverted: List<RestoreItem> = emptyList(),
    val step: RestoreStep = RestoreStep.IDLE,
    val total: Int = 0,
    val restoredCount: Int = 0,
    val failedCount: Int = 0,
)

/** The report of reverted records, newest first, with the read-back compared to the old value. */
fun revertReport(records: List<JournalRecord>, limit: Int = MAX_ITEMS): List<RestoreItem> = records
    .filter { it.state == JournalState.REVERTED }
    .sortedByDescending { it.revertedMs ?: it.begunMs }
    .take(limit)
    .map { RestoreItem(it.featureId, it.target, it.sim?.index, it.revertedMs ?: it.begunMs, readBack(it)) }

/** Compares the read-back with the value from before the change. An item that did not exist reads back empty. */
fun readBack(record: JournalRecord): ReadBack {
    val read = record.readback ?: return ReadBack.NOT_READ
    val expected = if (record.prevAbsent) "" else record.prevValue ?: return ReadBack.NOT_READ
    return if (read == expected) ReadBack.MATCHES else ReadBack.DIFFERS
}

/** The bound on rows in each list, so that a large journal cannot slow the sheet. */
const val MAX_ITEMS: Int = 200

/**
 * The restore flow model. It reads the journal when a module binds it. When the sheet opens, it reads
 * the list of settings that a restore puts back and shows it for review. Only [onRestore], from the
 * Restore button, reverts every change through the enforcement service, newest first, with the progress
 * on the sheet. Cancel only closes the sheet and changes nothing.
 *
 * A revert to the stock value never waits for a call. The restore keeps running when the sheet
 * closes, so a closed sheet never leaves half of the changes in place. Without an enforcement
 * service the sheet says that restore is not available now and changes nothing.
 */
@HiltViewModel
class RestoreViewModel internal constructor(
    reader: JournalReader?,
    private val control: EnforcementControl? = null,
) : ViewModel() {
    @Inject
    internal constructor(
        reader: Optional<JournalReader>,
        control: Optional<EnforcementControl>,
    ) : this(reader.orElse(null), control.orElse(null))

    private val runState = MutableStateFlow(RunState())

    private val journal: Flow<List<JournalRecord>?> = reader?.let { source ->
        combine(source.revertible(), source.recent(MAX_ITEMS)) { revertible, recent -> revertible + recent }
            .map<List<JournalRecord>, List<JournalRecord>?> { all -> all.distinctBy { it.txnId } }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(null)
            }
    } ?: flowOf(null)

    /** The single screen state. */
    val uiState: StateFlow<RestoreUiState> = combine(journal, runState) { records, current ->
        RestoreUiState(
            review = current.review,
            reviewKnown = current.reviewKnown,
            reverted = revertReport(records.orEmpty()),
            step = current.step,
            total = current.progress?.total ?: 0,
            restoredCount = current.progress?.reverted ?: 0,
            failedCount = current.progress?.failed?.size ?: 0,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), RestoreUiState())

    /** The restore sheet opened. This reads the list for the review. It starts no restore. */
    fun onSheetOpened() {
        val step = runState.value.step
        if (step != RestoreStep.IDLE && step != RestoreStep.REVIEW) return
        val enforcement = control
        if (enforcement == null) {
            runState.update { it.copy(step = RestoreStep.NOT_AVAILABLE) }
            return
        }
        viewModelScope.launch {
            val preview = try {
                enforcement.restorePreview()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            runState.update { current ->
                // A restore that started meanwhile keeps its own step.
                if (current.step != RestoreStep.IDLE && current.step != RestoreStep.REVIEW) {
                    current
                } else {
                    current.copy(
                        step = RestoreStep.REVIEW,
                        review = preview.orEmpty().map {
                            RestoreReviewItem(
                                it.featureId, it.target, it.simIndex, it.currentValue, it.stockValue, it.stockSaved,
                                it.currentKey, it.stockKey,
                            )
                        },
                        reviewKnown = preview != null,
                    )
                }
            }
        }
    }

    /** Starts the restore: the Restore button of the review, and "Try again". One restore runs at a time. */
    fun onRestore() {
        if (runState.value.step == RestoreStep.RESTORING) return
        val enforcement = control
        if (enforcement == null) {
            runState.update { it.copy(step = RestoreStep.NOT_AVAILABLE) }
            return
        }
        runState.update { it.copy(step = RestoreStep.RESTORING, progress = null) }
        viewModelScope.launch {
            // A restore that the user started runs to its end, also when the sheet closes.
            withContext(NonCancellable) {
                val end = try {
                    enforcement.restoreEverything().collect { progress ->
                        runState.update { it.copy(progress = progress) }
                    }
                    RestoreStep.DONE
                } catch (_: Exception) {
                    RestoreStep.FAILED
                }
                runState.update { it.copy(step = end) }
            }
        }
    }

    private data class RunState(
        val step: RestoreStep = RestoreStep.IDLE,
        val progress: RestoreProgress? = null,
        val review: List<RestoreReviewItem> = emptyList(),
        val reviewKnown: Boolean = true,
    )

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

/** The journal source of the restore flow. Empty until a module binds it. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class RestoreSourcesModule {
    @BindsOptionalOf
    abstract fun journalReader(): JournalReader
}
