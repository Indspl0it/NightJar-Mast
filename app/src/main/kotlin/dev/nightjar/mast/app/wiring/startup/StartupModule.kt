package dev.nightjar.mast.app.wiring.startup

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.Module
import dagger.Provides
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds
import dev.nightjar.mast.app.wiring.capability.BridgeCapabilityWiring
import dev.nightjar.mast.app.wiring.contextbus.ContextBusWiring
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Provider
import javax.inject.Qualifier
import javax.inject.Singleton

/**
 * Marks the process-long scope that app-start tasks pass to the parts they start, for example
 * `RecorderController.start(scope)` or `JournalStartupResolver.start(scope)`.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AppStartScope

/**
 * Declares the set of [AppStartTask]s and adds the capability wiring to it. Other wiring modules
 * add their tasks (for example the recorder controller and the journal start-up resolver) with
 * `@Provides @IntoSet`, using an order from [AppStartOrder] and the [AppStartScope] scope:
 *
 * ```
 * @Provides @IntoSet
 * fun journalTask(resolver: Provider<JournalStartupResolver>, @AppStartScope scope: CoroutineScope): AppStartTask =
 *     object : AppStartTask {
 *         override val name = "journal_resolver"
 *         override val order = AppStartOrder.JOURNAL_RESOLVER
 *         override fun start() { resolver.get().start(scope) }
 *     }
 * ```
 *
 * Take the started part as a `Provider`, so it is built in [AppStartTask.start], after the early steps.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class StartupModule {
    @Multibinds
    abstract fun appStartTasks(): Set<AppStartTask>

    companion object {
        private const val SCOPE_TAG = "NightJarAppStart"

        /** A failed job is logged and never cancels the other jobs or crashes the app. */
        @Provides
        @Singleton
        @AppStartScope
        fun appStartScope(): CoroutineScope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
                NjLog.e(SCOPE_TAG, "An app-start job failed.", error)
            },
        )

        /**
         * The capability wiring: the wiring is built and started on the start-up thread (building
         * it reads the disk), and only the foreground observer is added on the main thread, which
         * the process lifecycle requires.
         */
        @Provides
        @IntoSet
        fun capabilityWiringTask(wiring: Provider<BridgeCapabilityWiring>): AppStartTask =
            MainThreadHandoffTask(
                name = CAPABILITY_TASK,
                order = AppStartOrder.CAPABILITY_WIRING,
                prepare = { wiring.get().also { it.start() } },
                onMain = { built ->
                    ProcessLifecycleOwner.get().lifecycle.addObserver(
                        object : DefaultLifecycleObserver {
                            override fun onStart(owner: LifecycleOwner) {
                                built.onForeground()
                            }
                        },
                    )
                },
                mainThread = MAIN_THREAD,
            )

        /** The name of the capability wiring task in logs. */
        const val CAPABILITY_TASK: String = "capability_wiring"

        private val MAIN_THREAD: (Runnable) -> Unit = { Handler(Looper.getMainLooper()).post(it) }
    }
}

/**
 * A start task whose main part needs the main thread. [prepare] runs on the start-up thread (it may
 * build the graph and touch the disk), then [onMain] gets its result on [mainThread]. A [prepare]
 * that throws fails the task, and [onMain] is not called. A failure in [onMain] is logged by the
 * main-thread handler of the app, so it never stops the start-up thread.
 */
internal class MainThreadHandoffTask<T>(
    override val name: String,
    override val order: Int,
    private val prepare: () -> T,
    private val onMain: (T) -> Unit,
    private val mainThread: (Runnable) -> Unit,
) : AppStartTask {
    private val started = AtomicBoolean(false)

    override fun start() {
        if (!started.compareAndSet(false, true)) return
        val prepared = prepare()
        mainThread(
            Runnable {
                try {
                    onMain(prepared)
                } catch (e: RuntimeException) {
                    NjLog.e(HANDOFF_TAG, "The main-thread part of start task $name failed.", e)
                }
            },
        )
    }

    private companion object {
        const val HANDOFF_TAG = "NightJarStartup"
    }
}

/** Gives the application class the parts of the startup list, one call each, in run order. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface AppStartEntryPoint {
    /** Building the wiring starts the context stage and the snapshot saves. */
    fun contextBusWiring(): ContextBusWiring

    fun appStartTasks(): Set<@JvmSuppressWildcards AppStartTask>
}

/** Builds the startup list of the app from the Hilt graph. */
object AppStartupFactory {
    private const val TAG = "NightJarStartup"

    private const val THREAD_NAME = "NightJarStartup"

    /**
     * The startup list for [application]. Call [AppStartup.run] from `onCreate`. The bus wiring
     * and every task start on one new background thread.
     */
    fun create(application: Application): AppStartup {
        val entry = EntryPointAccessors.fromApplication(application, AppStartEntryPoint::class.java)
        return AppStartup(
            earlySteps = listOf(
                // A function with a block body returns Unit; the wiring object itself is not needed.
                AppStartup.CONTEXT_BUS_STEP to fun() {
                    entry.contextBusWiring()
                },
            ),
            tasks = { entry.appStartTasks() },
            log = StartupLog { step, error -> NjLog.e(TAG, "Startup step $step failed.", error) },
            background = { work -> Thread(work, THREAD_NAME).start() },
        )
    }
}
