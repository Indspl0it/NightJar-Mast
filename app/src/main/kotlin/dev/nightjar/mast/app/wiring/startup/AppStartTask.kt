package dev.nightjar.mast.app.wiring.startup

/**
 * One part of the app that must start at process start.
 *
 * A module contributes its task with `@Provides @IntoSet` in a Hilt module. The startup list runs
 * the tasks after the early steps, in [order], and by [name] when two tasks
 * have the same order. A task that throws is logged and the next task still runs.
 *
 * Keep the task object light: the whole set is built in one step, so do the real work, and the
 * lookup of heavy dependencies, in [start].
 */
interface AppStartTask {
    /** A short stable name for logs, for example `capability_wiring`. */
    val name: String

    /** The position in the startup list. Lower runs first. See [AppStartOrder]. */
    val order: Int

    /**
     * Starts the part. Called once, on the start-up background thread, never on the main thread,
     * one task after the other. It may resolve the object graph and touch the disk. Long work
     * (waits, network, loops) goes into a coroutine in the [AppStartScope] scope, because the next
     * task waits for this one. A call that must run on the main thread (for example a lifecycle
     * observer) is posted to the main thread by the task.
     */
    fun start()
}

/**
 * The order values of the app-start tasks. The early steps are not tasks: they always run before
 * every task, whatever its order.
 */
object AppStartOrder {
    /**
     * The store start: a database recovery that an earlier process deferred, an interrupted wipe,
     * then the recovery watcher. It runs before every task that uses the database.
     */
    const val STORE: Int = 50

    /** The capability wiring: root check, bridge health and the capability registry. */
    const val CAPABILITY_WIRING: Int = 100

    /**
     * The enforcement journal start-up resolver, when its wiring contributes a task. It runs
     * before the recorder: radio changes that a stop interrupted settle first, and every new
     * change is refused until it has run.
     */
    const val JOURNAL_RESOLVER: Int = 150

    /** The recorder wiring, when its wiring contributes a task. */
    const val RECORDER: Int = 200

    /** Parts with no order requirement. */
    const val DEFAULT: Int = 1_000
}
