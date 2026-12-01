package dev.nightjar.mast

import android.app.Application
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.DelegatingWorkerFactory
import androidx.work.WorkerFactory
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.HiltAndroidApp
import dev.nightjar.mast.app.logging.AndroidLogSink
import dev.nightjar.mast.app.wiring.startup.AppStartupFactory
import dev.nightjar.mast.app.wiring.surface.SurfaceEntryPoint
import dev.nightjar.mast.ui.surface.tile.SurfaceProtection
import dev.nightjar.mast.ui.surface.tile.SurfaceStateHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Application class. It starts Hilt dependency injection, then runs the startup list: the early
 * steps and then the app-start tasks, all on one background thread, so `onCreate` builds no other
 * part of the graph.
 *
 * It gives WorkManager one delegating worker factory: first the Hilt worker factory, so Hilt
 * workers (for example the recorder minute rollup) get their dependencies, then the factories that
 * modules add to the set (for example the download workers). WorkManager starts on demand with
 * this configuration; the manifest removes its default start-up initializer.
 *
 * It is the [SurfaceStateHost] of the quick settings tile and the home screen widget. The graph
 * part behind the surface state is looked up only when a collector starts, on a background
 * thread, so the tile service never builds it on the main thread.
 */
@HiltAndroidApp
class NightJarApplication :
    Application(),
    Configuration.Provider,
    SurfaceStateHost {

    /** Injected in `super.onCreate()`. It holds only the worker factories, so it is light. */
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    /** The worker factories of the modules. Each builds its dependencies only for its own workers. */
    @Inject
    lateinit var moduleWorkerFactories: Set<@JvmSuppressWildcards WorkerFactory>

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(combinedWorkerFactory(workerFactory, moduleWorkerFactories))
            .apply {
                // Debug builds only: WorkManager logs when it starts, stops and schedules work.
                if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) setMinimumLoggingLevel(Log.INFO)
            }
            .build()

    override fun onCreate() {
        super.onCreate()
        AndroidLogSink.install()
        AppStartupFactory.create(this).run()
    }

    override fun surfaceProtection(): Flow<SurfaceProtection> = flow {
        val entry = EntryPointAccessors.fromApplication(this@NightJarApplication, SurfaceEntryPoint::class.java)
        emitAll(entry.surfaceProtectionSource().states())
    }.flowOn(Dispatchers.Default)

    override fun surfaceSeen() {
        // The graph part is built off the main thread, as for the state.
        seenScope.launch {
            EntryPointAccessors.fromApplication(this@NightJarApplication, SurfaceEntryPoint::class.java)
                .surfaceSeen()
                .seen()
        }
    }

    private val seenScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    internal companion object {
        /** The Hilt factory first, then each module factory. The first one that builds a worker wins. */
        fun combinedWorkerFactory(hilt: WorkerFactory, modules: Set<WorkerFactory>): WorkerFactory =
            DelegatingWorkerFactory().apply {
                addFactory(hilt)
                modules.forEach(::addFactory)
            }
    }
}
