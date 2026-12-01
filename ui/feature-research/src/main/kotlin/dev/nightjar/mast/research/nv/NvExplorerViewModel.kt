package dev.nightjar.mast.research.nv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.research.write.ResearchWriteRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/** What a directory listing knows. */
sealed interface DirState {
    data object Loading : DirState

    data class Listed(val entries: List<EfsEntry>) : DirState

    /** The listing failed for [reason]. */
    data class Failed(val reason: EfsFailure) : DirState
}

/** One opened file. */
sealed interface FileState {
    data object Loading : FileState

    /**
     * The file bytes. [truncated] is true when the file is larger than the read limit.
     * [decoded] is the profile's decoded value, when the profile has an encoding for the path.
     */
    data class Read(val bytes: ByteArray, val truncated: Boolean, val policy: NvPolicy?, val decoded: String?) : FileState {
        override fun equals(other: Any?): Boolean =
            other is Read && bytes.contentEquals(other.bytes) && truncated == other.truncated &&
                policy == other.policy && decoded == other.decoded

        override fun hashCode(): Int = bytes.contentHashCode() * 31 + (decoded?.hashCode() ?: 0)
    }

    /** The read failed for [reason]. */
    data class Failed(val reason: EfsFailure) : FileState
}

/**
 * The state of the NV explorer.
 *
 * @property writesLocked Kept for the fixed states of the UI tests. The write part of an open file has its
 *   own conditions ([dev.nightjar.mast.research.unlock.WriteReadinessViewModel]).
 */
data class NvExplorerUiState(
    val available: Boolean = false,
    val path: String = ROOT,
    val dir: DirState = DirState.Loading,
    val openFile: EfsEntry? = null,
    val file: FileState? = null,
    val policies: Map<String, NvPolicy> = emptyMap(),
    val writesLocked: Boolean = true,
) {
    companion object {
        const val ROOT: String = "/"
    }
}

/** The NV explorer. It lists the EFS2 tree one directory at a time and reads files. It never writes. */
@HiltViewModel
class NvExplorerViewModel @Inject constructor(
    private val efs: Optional<EfsReader>,
    private val rules: Optional<ProfileNvRules>,
    private val audit: Optional<ResearchAuditLog>,
) : ViewModel() {
    private val state = MutableStateFlow(NvExplorerUiState(available = efs.isPresent))
    private var listJob: Job? = null
    private var fileJob: Job? = null

    val uiState: StateFlow<NvExplorerUiState> = state.asStateFlow()
        .onStart { if (efs.isPresent && state.value.dir == DirState.Loading) open(state.value.path) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), state.value)

    /** Opens the directory at [path]. A path that is not safe is refused. */
    fun open(path: String) {
        if (!efs.isPresent || !NvFormat.isSafePath(path)) return
        listJob?.cancel()
        state.update { it.copy(path = path, dir = DirState.Loading, openFile = null, file = null) }
        listJob = viewModelScope.launch {
            val listed = attempt { efs.get().list(path) }
            recordRead(path)
            listed.exceptionOrNull()?.let {
                NjLog.w(TAG, "The EFS directory list failed: ${failureOf(listed)} (${it::class.java.simpleName}).")
            }
            val entries = listed.getOrNull()
                ?.filter { it.name.isNotBlank() && it.name != "." && it.name != ".." && NvFormat.isSafePath(it.path) }
                ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            val policies = entries.orEmpty().associate { it.path to policyOf(it.path) }.filterValues { it != null }
                .mapValues { it.value!! }
            state.update { current ->
                if (current.path != path) current
                else current.copy(dir = entries?.let { DirState.Listed(it) } ?: DirState.Failed(failureOf(listed)), policies = policies)
            }
        }
    }

    /** Opens the parent directory. Does nothing at the root. */
    fun up() {
        if (state.value.openFile != null) {
            closeFile()
            return
        }
        NvFormat.parent(state.value.path)?.let(::open)
    }

    /** Reads the file [entry]. */
    fun openFile(entry: EfsEntry) {
        if (!efs.isPresent || entry.isDirectory || !NvFormat.isSafePath(entry.path)) return
        fileJob?.cancel()
        state.update { it.copy(openFile = entry, file = FileState.Loading) }
        fileJob = viewModelScope.launch {
            val read = attempt { efs.get().read(entry.path, MAX_READ + 1) }
            recordRead(entry.path)
            val policy = policyOf(entry.path)
            val bytes = read.getOrNull()
            val result = if (bytes == null) {
                NjLog.w(TAG, "The EFS file read failed: ${failureOf(read)} (${read.exceptionOrNull()?.let { it::class.java.simpleName }}).")
                FileState.Failed(failureOf(read))
            } else {
                val kept = bytes.copyOf(minOf(bytes.size, MAX_READ))
                FileState.Read(
                    bytes = kept,
                    truncated = bytes.size > MAX_READ,
                    policy = policy,
                    decoded = policy?.encoding?.let { NvFormat.decode(kept, it) },
                )
            }
            state.update { if (it.openFile == entry) it.copy(file = result) else it }
        }
    }

    fun closeFile() {
        fileJob?.cancel()
        state.update { it.copy(openFile = null, file = null) }
    }

    /** Lists the current directory again. */
    fun refresh() = open(state.value.path)

    private fun policyOf(path: String): NvPolicy? =
        if (!rules.isPresent) null else runCatching { rules.get().policy(path) }.getOrNull()

    private suspend fun recordRead(target: String) {
        if (!audit.isPresent) return
        guarded { audit.get().record(TOOL, target, isWrite = false) }
    }

    private suspend fun <T> guarded(block: suspend () -> T): T? = attempt(block).getOrNull()

    /** Runs [block]. Cancellation goes on; any other exception becomes a failed result. */
    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Result.failure(error)
    }

    /** The reason of a failed [result]: the reader's reason when it gave one, else [EfsFailure.FAILED]. */
    private fun failureOf(result: Result<*>): EfsFailure =
        (result.exceptionOrNull() as? EfsReadException)?.failure ?: EfsFailure.FAILED

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
        const val TOOL: String = "nv_explorer"
        private const val TAG = "NightJarResearch"

        /**
         * True when [file] can be written: the whole value was read, and the value fits one
         * research write. Any path can be written; the bridge bans only the IMEI item.
         */
        fun canWrite(file: FileState.Read): Boolean =
            !file.truncated && file.bytes.size <= ResearchWriteRequest.MAX_VALUE_BYTES

        /** The largest file part the explorer reads: 64 KiB. */
        const val MAX_READ: Int = 64 * 1024
    }
}
