package dev.nightjar.mast.hook.core

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * One hook's own single background thread. The queue is bounded: when it is full, new work is
 * dropped and counted, so the hooked thread never waits. The thread is a daemon and stops after
 * [idleSeconds] without work. It starts again on the next task.
 */
internal class BackgroundRunner(
    hookId: String,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    idleSeconds: Long = DEFAULT_IDLE_SECONDS,
) {
    private val executor: ThreadPoolExecutor = ThreadPoolExecutor(
        1,
        1,
        idleSeconds,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(queueCapacity),
        ThreadFactory { task ->
            Thread(task, "nj-hook-$hookId").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }

    /** Queues [task]. Returns false, without blocking, when the queue is full or the runner stopped. */
    fun submit(task: Runnable): Boolean = try {
        executor.execute(task)
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    companion object {
        const val DEFAULT_QUEUE_CAPACITY: Int = 256
        const val DEFAULT_IDLE_SECONDS: Long = 30
    }
}
