package dev.nightjar.mast.app.wiring.resume

import android.content.Context
import androidx.work.WorkManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.alerts.mute.MuteRepository
import dev.nightjar.mast.alerts.pipeline.AlertPipeline
import dev.nightjar.mast.app.wiring.bringup.appStarts
import dev.nightjar.mast.app.wiring.bringup.appStops
import dev.nightjar.mast.app.wiring.monitoring.MonitoringServiceController
import dev.nightjar.mast.app.wiring.monitoring.MonitoringServiceState
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.baseline.store.BaselineStore
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.enforcement.journal.JournalStartupResolver
import dev.nightjar.mast.recorder.raw.RawFrameCopier
import dev.nightjar.mast.recorder.replay.runner.ReplayRunner
import dev.nightjar.mast.recorder.replay.runner.ReplayWork
import dev.nightjar.mast.recorder.runtime.RecorderController
import dev.nightjar.mast.replay.pipeline.correlation.CorrelationPipeline
import dev.nightjar.mast.store.lock.AppLockSettings
import dev.nightjar.mast.store.lock.DataStoreAppLockSettings
import dev.nightjar.mast.store.writer.StoreBatchingWriter
import dev.nightjar.mast.store.prefs.ResearchModeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import javax.inject.Provider

/**
 * The parts that wait for an event after a failure are woken from here. There is no retry timer in
 * the app: each part keeps a failed step until [ResumeSignal] fires (the app comes to the
 * foreground, the user unlocks the phone, a new bridge session comes up), and then it tries again.
 * A part that is not built yet is not built by this task: it is built when the app needs it, and
 * reads fresh state then.
 *
 * Also here: the marks at the app stop, and the replay runs that were not finished at app start.
 */
@Module
@InstallIn(SingletonComponent::class)
object ResumeRetryWiringModule {
    /** After every other task, so each part exists when the first event comes. */
    private const val ORDER: Int = AppStartOrder.DEFAULT + 110

    /** The retries of the parts that have one, on each resume event. */
    @Provides
    @IntoSet
    fun resumeRetryTask(
        resume: ResumeSignal,
        journal: Provider<JournalStartupResolver>,
        writer: Provider<StoreBatchingWriter>,
        rawCopier: Provider<RawFrameCopier>,
        appLock: Provider<AppLockSettings>,
        correlation: Provider<CorrelationPipeline>,
        alerts: Provider<AlertPipeline>,
        mutes: Provider<MuteRepository>,
        researchMode: Provider<ResearchModeState>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "resume_retries"
        override val order: Int = ORDER

        override fun start() {
            val steps = ResumeSteps.build {
                step("journal") { journal.get().retry() }
                step("batching writer") { writer.get().retryNow() }
                step("raw frames") { rawCopier.get().retryNow() }
                step("app lock") { (appLock.get() as? DataStoreAppLockSettings)?.retry() }
                step("correlation") { correlation.get().requestTick() }
                step("alerts") { alerts.get().refresh() }
                step("mutes") { mutes.get().refresh() }
                step("research mode") { researchMode.get().retry() }
            }
            resume.generation.drop(1).onEach { steps.run() }.launchIn(scope)
        }
    }

    /** At each app stop: the recorder alive mark and the baseline save. */
    @Provides
    @IntoSet
    fun appStopTask(
        recorder: Provider<RecorderController>,
        baseline: Provider<BaselineStore>,
        foregroundService: Provider<MonitoringServiceController>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "app_stop_marks"
        override val order: Int = ORDER

        override fun start() {
            val steps = ResumeSteps.build {
                step("recorder mark") {
                    val held = foregroundService.get().state.value == MonitoringServiceState.RUNNING
                    recorder.get().markBackground(processHeld = held)
                }
                step("baseline save") { baseline.get().save() }
            }
            appStops().onEach { steps.run() }.launchIn(scope)
        }
    }

    /** At each app start: the background time with no foreground service becomes a monitoring gap. */
    @Provides
    @IntoSet
    fun appStartGapTask(
        recorder: Provider<RecorderController>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "app_start_gap"
        override val order: Int = ORDER

        override fun start() {
            appStarts().onEach {
                try {
                    recorder.get().markForeground()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    NjLog.w("NightJarResume", "The background gap could not be recorded.")
                }
            }.launchIn(scope)
        }
    }

    /** The replay runs that were queued or running when the app last stopped are queued again. */
    @Provides
    @IntoSet
    fun replayResumeTask(
        @ApplicationContext context: Context,
        runner: Provider<ReplayRunner>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "replay_resume"
        override val order: Int = ORDER

        override fun start() {
            val steps = ResumeSteps.build {
                step("replay resume") { ReplayWork.resumeUnfinished(runner.get(), WorkManager.getInstance(context)) }
            }
            scope.launch { steps.run() }
        }
    }
}

/**
 * A list of named steps. [run] runs each one in order. A step that fails is logged and the next
 * step still runs; the step runs again at the next event. A cancel goes up.
 */
internal class ResumeSteps private constructor(
    private val steps: List<Pair<String, suspend () -> Unit>>,
    private val warn: (String, Throwable) -> Unit,
) {
    /** Collects the steps. */
    class Builder {
        internal val steps = mutableListOf<Pair<String, suspend () -> Unit>>()

        /** Adds the step [name]. */
        fun step(name: String, block: suspend () -> Unit) {
            steps += name to block
        }
    }

    suspend fun run() {
        for ((what, step) in steps) {
            try {
                step()
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                warn("The step \"$what\" failed. It runs again at the next event.", e)
            }
        }
    }

    companion object {
        private const val TAG = "NightJarResumeRetry"

        fun build(
            warn: (String, Throwable) -> Unit = { text, error -> NjLog.w(TAG, text, error) },
            init: Builder.() -> Unit,
        ): ResumeSteps = ResumeSteps(Builder().apply(init).steps.toList(), warn)
    }
}
