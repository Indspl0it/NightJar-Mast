package dev.nightjar.mast.app.wiring.startup

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppStartupTest {
    private val calls = mutableListOf<String>()
    private val failures = mutableListOf<String>()
    private val log = StartupLog { step, _ -> failures += step }

    private fun task(name: String, order: Int, fail: Boolean = false): AppStartTask = object : AppStartTask {
        override val name: String = name
        override val order: Int = order

        override fun start() {
            calls += name
            if (fail) throw IllegalStateException("task $name failed")
        }
    }

    private fun earlySteps(busFails: Boolean = false): List<Pair<String, () -> Unit>> =
        listOf(
            AppStartup.CONTEXT_BUS_STEP to {
                calls += AppStartup.CONTEXT_BUS_STEP
                if (busFails) throw IllegalStateException("bus failed")
            },
        )

    /** Runs the background part at once, on the test thread. */
    private val inline: (Runnable) -> Unit = { it.run() }

    private fun startup(
        tasks: () -> Collection<AppStartTask>,
        busFails: Boolean = false,
        background: (Runnable) -> Unit = inline,
    ) = AppStartup(earlySteps(busFails), tasks, log, background)

    @Test
    fun the_bus_wiring_starts_before_every_task_whatever_the_task_order() {
        val tasks = listOf(
            task("late", AppStartOrder.DEFAULT),
            task("negative", Int.MIN_VALUE),
            task(CAPABILITY, AppStartOrder.CAPABILITY_WIRING),
            task("journal", AppStartOrder.JOURNAL_RESOLVER),
            task("recorder", AppStartOrder.RECORDER),
        )
        val startup = startup({ calls += "read_tasks"; tasks })

        val steps = startup.run()

        assertEquals(
            listOf(
                AppStartup.CONTEXT_BUS_STEP,
                "read_tasks",
                "negative",
                CAPABILITY,
                "journal",
                "recorder",
                "late",
            ),
            calls,
        )
        assertTrue(steps.all { it.ok })
        assertTrue(failures.isEmpty())
    }

    @Test
    fun a_throwing_task_does_not_stop_the_rest() {
        val tasks = setOf(
            task("a", 1),
            task("b", 2, fail = true),
            task("c", 3),
        )
        val steps = startup({ tasks }).run()

        assertEquals(listOf(AppStartup.CONTEXT_BUS_STEP, "a", "b", "c"), calls)
        assertEquals(listOf("b"), failures)
        assertEquals(
            listOf(
                StartupStep(AppStartup.CONTEXT_BUS_STEP, true),
                StartupStep("a", true),
                StartupStep("b", false),
                StartupStep("c", true),
            ),
            steps,
        )
    }

    @Test
    fun a_throwing_early_step_does_not_stop_the_rest() {
        val tasks = listOf(task(CAPABILITY, AppStartOrder.CAPABILITY_WIRING))
        startup({ tasks }, busFails = true).run()

        assertEquals(listOf(AppStartup.CONTEXT_BUS_STEP, CAPABILITY), calls)
        assertEquals(listOf(AppStartup.CONTEXT_BUS_STEP), failures)
    }

    @Test
    fun a_task_set_that_cannot_be_built_is_logged_after_the_early_steps_ran() {
        val steps = startup({ throw IllegalStateException("no graph") }).run()

        assertEquals(listOf(AppStartup.CONTEXT_BUS_STEP), calls)
        assertEquals(listOf(AppStartup.TASK_SET_STEP), failures)
        assertEquals(StartupStep(AppStartup.TASK_SET_STEP, false), steps.last())
    }

    @Test
    fun equal_orders_run_by_name_and_the_list_runs_once() {
        val tasks = listOf(task("b", 5), task("a", 5), task("c", 5))
        val startup = startup({ tasks })

        startup.run()
        val second = startup.run()

        assertEquals(listOf(AppStartup.CONTEXT_BUS_STEP, "a", "b", "c"), calls)
        assertTrue(second.isEmpty())
    }

    @Test
    fun an_empty_task_set_runs_only_the_early_steps() {
        val steps = startup({ emptySet() }).run()

        assertEquals(listOf(AppStartup.CONTEXT_BUS_STEP), calls)
        assertEquals(1, steps.size)
    }

    @Test
    fun nothing_runs_on_the_calling_thread_and_the_task_set_is_read_in_the_background() {
        val queued = mutableListOf<Runnable>()
        val tasks = listOf(task("a", 1))
        val steps = startup({ calls += "read_tasks"; tasks }, background = { queued += it }).run()

        // Before the background part runs, nothing ran and no task or task set was built.
        assertTrue(calls.isEmpty())
        assertTrue(steps.isEmpty())

        queued.single().run()
        assertEquals(listOf(AppStartup.CONTEXT_BUS_STEP, "read_tasks", "a"), calls)
    }

    @Test
    fun the_background_part_runs_on_another_thread() {
        val caller = Thread.currentThread()
        var taskThread: Thread? = null
        val task = object : AppStartTask {
            override val name: String = "thread_probe"
            override val order: Int = 1
            override fun start() {
                taskThread = Thread.currentThread()
            }
        }
        val worker = java.util.concurrent.atomic.AtomicReference<Thread>()
        startup({ listOf(task) }, background = { work -> Thread(work).also { worker.set(it) }.start() }).run()
        worker.get().join(5_000)

        assertTrue(taskThread != null && taskThread !== caller)
    }

    @Test
    fun a_refused_background_start_is_logged_and_runs_no_task_on_the_caller() {
        val steps = startup({ calls += "read_tasks"; listOf(task("a", 1)) }, background = {
            throw IllegalStateException("no thread")
        }).run()

        assertTrue(calls.isEmpty())
        assertEquals(listOf(AppStartup.BACKGROUND_STEP), failures)
        assertEquals(StartupStep(AppStartup.BACKGROUND_STEP, false), steps.last())
    }

    @Test
    fun a_handoff_task_prepares_on_its_thread_and_posts_only_the_main_part() {
        val posted = mutableListOf<Runnable>()
        var prepared = 0
        val received = mutableListOf<String>()
        val task = MainThreadHandoffTask(
            name = "handoff",
            order = 1,
            prepare = { prepared++; "wiring" },
            onMain = { received += it },
            mainThread = { posted += it },
        )

        task.start()
        task.start()

        assertEquals(1, prepared)
        assertTrue(received.isEmpty(), "The main part waits for the main thread")
        posted.single().run()
        assertEquals(listOf("wiring"), received)
    }

    @Test
    fun a_handoff_task_whose_prepare_fails_posts_nothing() {
        val posted = mutableListOf<Runnable>()
        val task = MainThreadHandoffTask<String>(
            name = "handoff",
            order = 1,
            prepare = { throw IllegalStateException("graph failed") },
            onMain = { },
            mainThread = { posted += it },
        )
        val steps = startup({ listOf(task) }).run()

        assertTrue(posted.isEmpty())
        assertEquals(StartupStep("handoff", false), steps.last())
    }

    @Test
    fun a_failing_main_part_does_not_throw_on_the_main_thread() {
        val posted = mutableListOf<Runnable>()
        MainThreadHandoffTask(
            name = "handoff",
            order = 1,
            prepare = { 1 },
            onMain = { throw IllegalStateException("observer failed") },
            mainThread = { posted += it },
        ).start()

        posted.single().run()
    }

    @Test
    fun the_order_constants_put_capability_before_journal_before_recorder() {
        assertTrue(AppStartOrder.CAPABILITY_WIRING < AppStartOrder.JOURNAL_RESOLVER)
        assertTrue(AppStartOrder.JOURNAL_RESOLVER < AppStartOrder.RECORDER)
        assertTrue(AppStartOrder.RECORDER < AppStartOrder.DEFAULT)
    }

    private companion object {
        const val CAPABILITY = "capability_wiring"
    }
}
