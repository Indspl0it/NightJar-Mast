package dev.nightjar.mast.research.plugins

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.research.home.ResearchIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.Optional
import javax.inject.Inject

/** Whether a plug-in can run on this phone. */
enum class PluginAvailability {
    AVAILABLE,

    /** A required capability is missing. [PluginRow.missing] names it. */
    MISSING_CAPABILITY,

    /** This build cannot read the capabilities of the phone. Never shown as available. */
    UNKNOWN,
}

/**
 * One row of the plug-in list.
 *
 * @property version The descriptor version, or null when the stored file is no longer valid.
 * @property required The required capability IDs (all, then any).
 * @property missing The required capabilities that this phone lacks.
 * @property valid False when the stored file fails the checks of this app version.
 */
data class PluginRow(
    val id: String,
    val version: Int?,
    val required: List<String>,
    val missing: List<String>,
    val availability: PluginAvailability,
    val disabled: Boolean,
    val valid: Boolean,
)

/** The state of the last import. */
sealed interface PluginImport {
    data object Idle : PluginImport

    data object Working : PluginImport

    /** Stored. [replaced] is the older version that it replaced, or null. */
    data class Done(val id: String, val version: Int, val replaced: Int?) : PluginImport

    data class Invalid(val problems: List<PluginProblem>) : PluginImport

    /** A plug-in with this ID and the same or a higher version is already stored. */
    data class NotNewer(val id: String, val stored: Int, val imported: Int) : PluginImport

    data object TooLarge : PluginImport

    data object Failed : PluginImport
}

/** A file that waits for the user to choose where to save it. */
data class PendingWrite(val fileName: String, val text: String)

/** The result of the last delete, disable, export or template action. */
enum class PluginNotice { DELETED, DELETE_FAILED, SAVED, SAVE_FAILED, NO_TEMPLATE, CHANGE_FAILED }

/**
 * The plug-in list.
 *
 * @property runtimeAvailable False when this build has no runtime registry: plug-ins are stored
 *   and checked, but they do not run.
 */
data class PluginsUiState(
    val loading: Boolean = true,
    val plugins: List<PluginRow> = emptyList(),
    val runtimeAvailable: Boolean = false,
    val import: PluginImport = PluginImport.Idle,
    val pendingWrite: PendingWrite? = null,
    val notice: PluginNotice? = null,
)

private data class Local(
    val import: PluginImport = PluginImport.Idle,
    val pendingWrite: PendingWrite? = null,
    val notice: PluginNotice? = null,
)

/** Plug-in import, storage, the list, disable, delete, export and the starter file. */
@HiltViewModel
class PluginsViewModel internal constructor(
    private val store: PluginStore,
    private val documents: PluginDocuments?,
    private val compiler: PluginCompiler?,
    private val registry: LocalAnalyzerRegistry?,
    capabilities: DeviceCapabilities?,
    private val audit: ResearchAudit?,
    private val io: CoroutineDispatcher,
) : ViewModel() {
    @Inject
    internal constructor(
        store: PluginStore,
        documents: PluginDocuments,
        compiler: Optional<PluginCompiler>,
        registry: Optional<LocalAnalyzerRegistry>,
        capabilities: Optional<DeviceCapabilities>,
        audit: Optional<ResearchAudit>,
        @ResearchIo io: CoroutineDispatcher,
    ) : this(
        store,
        documents,
        compiler.orElse(null),
        registry.orElse(null),
        capabilities.orElse(null),
        audit.orElse(null),
        io,
    )

    private val local = MutableStateFlow(Local())
    private val work = Mutex()

    private val stored: Flow<List<StoredPlugin>?> = store.plugins()
        .map<List<StoredPlugin>, List<StoredPlugin>?> { it }
        .onStart { emit(null) }
        .catch { if (it is CancellationException) throw it else emit(emptyList()) }

    private val available: Flow<Set<CapabilityId>?> = capabilities?.available()
        ?.map<Set<CapabilityId>, Set<CapabilityId>?> { it }
        ?.catch { if (it is CancellationException) throw it else emit(null) }
        ?: flowOf(null)

    val uiState: StateFlow<PluginsUiState> = combine(stored, available, local) { stored, caps, local ->
        PluginsUiState(
            loading = stored == null,
            plugins = stored.orEmpty().map { row(it, caps) },
            runtimeAvailable = registry != null,
            import = local.import,
            pendingWrite = local.pendingWrite,
            notice = local.notice,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MS), PluginsUiState())

    /** Imports the YAML file at [uri], picked through the Storage Access Framework. */
    fun importFrom(uri: Uri) {
        val documents = documents ?: return
        startImport { documents.openRead(uri) }
    }

    /** Imports from [open]. Internal for tests. */
    internal fun startImport(open: () -> InputStream?) {
        if (local.value.import == PluginImport.Working) return
        local.update { it.copy(import = PluginImport.Working, notice = null) }
        viewModelScope.launch {
            val result = work.withLock { runImport(open) }
            local.update { it.copy(import = result) }
        }
    }

    private suspend fun runImport(open: () -> InputStream?): PluginImport {
        val text = try {
            withContext(io) {
                val stream = open() ?: return@withContext FAILED_READ
                // Null from the capped read means the file is over the limit.
                stream.use { readCapped(it, MAX_PLUGIN_CHARS) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FAILED_READ
        }
        if (text === FAILED_READ) return PluginImport.Failed.also { record("import", null, "failed") }
        if (text == null) return PluginImport.TooLarge.also { record("import", null, "refused") }
        return try {
            importText(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            record("import", null, "failed")
            PluginImport.Failed
        }
    }

    private suspend fun importText(text: String): PluginImport {
        val descriptor = when (val check = withContext(io) { checkPlugin(text) }) {
            is PluginCheck.Invalid -> {
                record("import", null, "refused")
                return PluginImport.Invalid(check.problems)
            }
            is PluginCheck.Valid -> check.descriptor
        }
        val compiled = compiler?.compile(descriptor, text).orEmpty()
        if (compiled.isNotEmpty()) {
            record("import", descriptor.id, "refused")
            return PluginImport.Invalid(compiled)
        }
        val old = store.plugins().first().firstOrNull { it.id == descriptor.id }
        val oldVersion = old?.let { (checkPlugin(it.yaml) as? PluginCheck.Valid)?.descriptor?.version }
        if (old != null && oldVersion != null && descriptor.version <= oldVersion) {
            record("import", descriptor.id, "refused")
            return PluginImport.NotNewer(descriptor.id, oldVersion, descriptor.version)
        }
        store.put(descriptor.id, text)
        register(descriptor, text)
        record("import", descriptor.id, "ok")
        return PluginImport.Done(descriptor.id, descriptor.version, oldVersion)
    }

    /** Turns plug-in [id] off or on. Off stops it in the runtime; on starts it again. */
    fun setDisabled(id: String, disabled: Boolean) {
        viewModelScope.launch {
            val ok = work.withLock {
                try {
                    store.setDisabled(id, disabled)
                    if (disabled) {
                        registry?.unregister(id)
                    } else {
                        val plugin = store.plugins().first().firstOrNull { it.id == id }
                        val check = plugin?.let { checkPlugin(it.yaml) }
                        if (check is PluginCheck.Valid) register(check.descriptor, plugin.yaml)
                    }
                    record(if (disabled) "disable" else "enable", id, "ok")
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
            }
            if (!ok) local.update { it.copy(notice = PluginNotice.CHANGE_FAILED) }
        }
    }

    /** Stops and removes plug-in [id]. */
    fun delete(id: String) {
        viewModelScope.launch {
            val removed = work.withLock {
                try {
                    registry?.unregister(id)
                    store.remove(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
            }
            record("delete", id, if (removed) "ok" else "failed")
            local.update { it.copy(notice = if (removed) PluginNotice.DELETED else PluginNotice.DELETE_FAILED) }
        }
    }

    /** Asks where to save plug-in [id]. The screen opens the save picker. */
    fun requestExport(id: String) {
        viewModelScope.launch {
            val plugin = try {
                store.plugins().first().firstOrNull { it.id == id }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: return@launch
            local.update { it.copy(pendingWrite = PendingWrite("${plugin.id}.yaml", plugin.yaml), notice = null) }
        }
    }

    /** Asks where to save the commented starter file. */
    fun requestTemplate() {
        viewModelScope.launch {
            val text = withContext(io) { documents?.template() }
            local.update {
                if (text == null) {
                    it.copy(notice = PluginNotice.NO_TEMPLATE)
                } else {
                    it.copy(pendingWrite = PendingWrite(TEMPLATE_NAME, text), notice = null)
                }
            }
        }
    }

    /** Writes the pending file to [uri], which the user chose in the save picker. */
    fun writeTo(uri: Uri) {
        val documents = documents ?: return
        writeWith { documents.openWrite(uri) }
    }

    /** Writes the pending file with [open]. Internal for tests. */
    internal fun writeWith(open: () -> java.io.OutputStream?) {
        val pending = local.value.pendingWrite ?: return
        local.update { it.copy(pendingWrite = null) }
        viewModelScope.launch {
            val ok = try {
                withContext(io) {
                    open()?.use { out -> out.write(pending.text.toByteArray(Charsets.UTF_8)) } != null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            local.update { it.copy(notice = if (ok) PluginNotice.SAVED else PluginNotice.SAVE_FAILED) }
        }
    }

    /** The user closed the save picker without a choice. */
    fun cancelWrite() {
        local.update { it.copy(pendingWrite = null) }
    }

    /** Clears the import result and the notice. */
    fun dismiss() {
        local.update {
            it.copy(import = if (it.import == PluginImport.Working) it.import else PluginImport.Idle, notice = null)
        }
    }

    private suspend fun register(descriptor: AnalyzerDescriptor, yaml: String) {
        registry?.register(descriptor, yaml, LOCAL_PLUGIN_ORIGIN)
    }

    private suspend fun record(action: String, target: String?, result: String) {
        try {
            audit?.record(AUDIT_TOOL, action, target, result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The audit table is best effort here; the action result is still shown.
        }
    }

    private fun row(plugin: StoredPlugin, caps: Set<CapabilityId>?): PluginRow {
        val descriptor = (checkPlugin(plugin.yaml) as? PluginCheck.Valid)?.descriptor
        val required = descriptor?.let { d -> (d.requires.all + d.requires.any).map { it.value } }.orEmpty()
        val missing = when {
            descriptor == null || caps == null -> emptyList()
            descriptor.requires.isSatisfiedBy(caps) -> emptyList()
            else -> {
                val all = descriptor.requires.all.filter { it !in caps }.map { it.value }
                val any = descriptor.requires.any
                all + if (any.isNotEmpty() && any.none { it in caps }) any.map { it.value } else emptyList()
            }
        }
        val availability = when {
            descriptor == null || caps == null -> PluginAvailability.UNKNOWN
            missing.isEmpty() -> PluginAvailability.AVAILABLE
            else -> PluginAvailability.MISSING_CAPABILITY
        }
        return PluginRow(
            id = plugin.id,
            version = descriptor?.version,
            required = required,
            missing = missing,
            availability = availability,
            disabled = plugin.disabled,
            valid = descriptor != null,
        )
    }

    private companion object {
        const val STOP_MS = 5_000L
        const val AUDIT_TOOL = "analyzer_plugins"
        const val TEMPLATE_NAME = "nightjar-analyzer-template.yaml"

        /** A marker that is never a real file text. */
        val FAILED_READ = String(charArrayOf('\u0000'))
    }
}
