package dev.nightjar.mast.research.plugins

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.flow.Flow

// The frozen API has no interfaces yet for the analyzer runtime compiler, the runtime registry of
// local analyzers, the device capability set or the research audit table. This package declares
// local interfaces with optional bindings; the owning modules bind them later. Until then the
// plug-in screen uses the descriptor checks of the shared API, stores files, and says what does
// not work yet.

/** The analyzer runtime compiler: bounded expressions and the supported apiLevel range. */
fun interface PluginCompiler {
    /** The problems of [descriptor] from [yaml], or an empty list when it compiles. */
    suspend fun compile(descriptor: AnalyzerDescriptor, yaml: String): List<PluginProblem>
}

/**
 * The runtime registry of local analyzers. A registered plug-in runs with origin
 * [LOCAL_PLUGIN_ORIGIN].
 */
interface LocalAnalyzerRegistry {
    /** Registers or replaces [descriptor]. */
    suspend fun register(descriptor: AnalyzerDescriptor, yaml: String, origin: String)

    /** Stops plug-in [id] and removes it from the runtime. */
    suspend fun unregister(id: String)
}

/** The capabilities that this phone has now. */
fun interface DeviceCapabilities {
    fun available(): Flow<Set<CapabilityId>>
}

/** The `research_audit` table. */
fun interface ResearchAudit {
    /** Writes one row. [result] is a short word such as "ok" or "refused". */
    suspend fun record(tool: String, action: String, target: String?, result: String)
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class PluginSourcesModule {
    @Binds
    abstract fun store(store: AppPluginStore): PluginStore

    @BindsOptionalOf
    abstract fun compiler(): PluginCompiler

    @BindsOptionalOf
    abstract fun registry(): LocalAnalyzerRegistry

    @BindsOptionalOf
    abstract fun capabilities(): DeviceCapabilities

    @BindsOptionalOf
    abstract fun audit(): ResearchAudit
}
