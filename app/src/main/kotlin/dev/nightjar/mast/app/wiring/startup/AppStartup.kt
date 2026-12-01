package dev.nightjar.mast.app.wiring.startup

import java.util.concurrent.atomic.AtomicBoolean

/** Receives the startup failures. The app writes them to the system log. */
fun interface StartupLog {
    /** [step] failed with [error]. The startup goes on with the next step. */
    fun failed(step: String, error: Throwable)
}

/** One step of the startup and how it ended. */
data class StartupStep(val name: String, val ok: Boolean)

/**
 * The ordered startup list of the app.
 *
 * Everything runs on one background thread, given by [background], so the calling thread (the main
 * thread in `onCreate`) does no work and touches no disk. In this order:
 *
 * 1. The early steps: the parts that every task needs, for example the event bus and the context
 *    stage.
 * 2. The [AppStartTask]s, sorted by [AppStartTask.order] and then [AppStartTask.name]. The set is
 *    read only after the early steps, on the background thread, so no task and none of its
 *    dependencies is built on the main thread or before the early steps.
 *
 * A step or task that throws is logged and the next one still runs. If the set itself cannot be
 * built, that is logged too. If [background] refuses the work, that is logged and no task runs:
 * running them on the main thread instead could stop the app at launch.
 *
 * Errors that the virtual machine cannot recover from ([VirtualMachineError], for example out of
 * memory) are not caught.
 *
 * @param earlySteps the steps that run first on the background thread, by name, in run order.
 * @param tasks reads the contributed tasks. Called once, on the background thread.
 * @param log receives each failure.
 * @param background runs the background part. The app gives it a new thread.
 */
class AppStartup(
    private val earlySteps: List<Pair<String, () -> Unit>>,
    private val tasks: () -> Collection<AppStartTask>,
    private val log: StartupLog,
    private val background: (Runnable) -> Unit,
) {
    private val started = AtomicBoolean(false)
    private val steps = ArrayList<StartupStep>()

    /**
     * Runs the list once. Returns the steps that ended before this call returns, in run order:
     * the background steps when [background] ran them at once, or the refusal of [background].
     * Returns an empty list when the list ran already.
     */
    fun run(): List<StartupStep> {
        if (!started.compareAndSet(false, true)) return emptyList()
        try {
            background(Runnable { runBackground() })
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            log.failed(BACKGROUND_STEP, e)
            record(StartupStep(BACKGROUND_STEP, ok = false))
        }
        return synchronized(steps) { steps.toList() }
    }

    private fun runBackground() {
        for ((name, step) in earlySteps) record(runStep(name, step))
        val ordered = try {
            tasks().sortedWith(compareBy<AppStartTask>({ it.order }, { it.name }))
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            log.failed(TASK_SET_STEP, e)
            record(StartupStep(TASK_SET_STEP, ok = false))
            return
        }
        for (task in ordered) {
            record(runStep(task.name) { task.start() })
        }
    }

    private fun record(step: StartupStep) {
        synchronized(steps) { steps += step }
    }

    private fun runStep(name: String, step: () -> Unit): StartupStep = try {
        step()
        StartupStep(name, ok = true)
    } catch (e: VirtualMachineError) {
        throw e
    } catch (e: Throwable) {
        log.failed(name, e)
        StartupStep(name, ok = false)
    }

    companion object {
        /** The step name of the context bus wiring. */
        const val CONTEXT_BUS_STEP: String = "context_bus_wiring"

        /** The step name used when the task set cannot be built. */
        const val TASK_SET_STEP: String = "app_start_tasks"

        /** The step name used when the background thread cannot be started. */
        const val BACKGROUND_STEP: String = "app_start_background"
    }
}
