package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.research.plugins.LocalAnalyzerRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The runtime registry of local plug-in analyzers.
 *
 * - The plug-ins run in their own detector scheduler, next to the bundled analyzers. Each change
 *   (register, replace, unregister) stops that scheduler and starts a new one with the new set.
 *   The plug-in states start empty again at each change.
 * - A plug-in runs live, like a bundled analyzer: its findings go the same way as the bundled findings.
 * - [loadStored] starts the stored plug-ins that are on, at app start. A stored plug-in that does
 *   not parse or compile is left out; the others run.
 *
 * @param A the compiled analyzer type. The app uses the compiled analyzers of the detection runtime.
 * @param compile compiles a descriptor, or gives null when it does not compile.
 * @param launch starts a scheduler for the plug-ins and returns its job.
 * @param io where parsing and compiling run.
 * @param parse reads a descriptor from YAML text, or gives null when it does not parse.
 */
class LocalPluginRuntime<A : Any>(
    private val compile: (AnalyzerDescriptor, String) -> A?,
    private val launch: (List<A>) -> Job,
    private val io: CoroutineDispatcher,
    private val parse: (String) -> AnalyzerDescriptor? = ::decodeOrNull,
) : LocalAnalyzerRegistry {
    private val mutex = Mutex()
    private val plugins = LinkedHashMap<String, A>()
    private var job: Job? = null
    private val mutableRunning = MutableStateFlow<Set<String>>(emptySet())

    /** The IDs of the plug-ins that run now. */
    val running: StateFlow<Set<String>> = mutableRunning.asStateFlow()

    /**
     * Registers or replaces [descriptor]. [origin] is always the local plug-in origin.
     * Throws [IllegalArgumentException] when the plug-in does not compile.
     */
    override suspend fun register(descriptor: AnalyzerDescriptor, yaml: String, origin: String) {
        val compiled = withContext(io) { compile(descriptor, yaml) }
            ?: throw IllegalArgumentException("The plug-in ${descriptor.id} does not compile.")
        mutex.withLock {
            plugins[descriptor.id] = compiled
            restartLocked()
        }
    }

    override suspend fun unregister(id: String) {
        mutex.withLock {
            if (plugins.remove(id) != null) restartLocked()
        }
    }

    /**
     * Starts the stored plug-ins [stored] (ID to YAML text) that parse and compile. A stored
     * plug-in whose descriptor ID is not its stored ID is left out.
     */
    suspend fun loadStored(stored: List<Pair<String, String>>) {
        val compiled = withContext(io) {
            stored.mapNotNull { (id, yaml) ->
                val descriptor = parse(yaml)?.takeIf { it.id == id } ?: return@mapNotNull null
                compile(descriptor, yaml)?.let { id to it }
            }
        }
        if (compiled.isEmpty()) return
        mutex.withLock {
            // A plug-in registered meanwhile is newer than its stored copy.
            for ((id, analyzer) in compiled) plugins.putIfAbsent(id, analyzer)
            restartLocked()
        }
    }

    private fun restartLocked() {
        job?.cancel()
        job = if (plugins.isEmpty()) null else launch(plugins.values.toList())
        mutableRunning.value = plugins.keys.toSet()
    }

    companion object {
        private fun decodeOrNull(yaml: String): AnalyzerDescriptor? = try {
            AnalyzerDescriptorYaml.decode(yaml)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        }
    }
}
