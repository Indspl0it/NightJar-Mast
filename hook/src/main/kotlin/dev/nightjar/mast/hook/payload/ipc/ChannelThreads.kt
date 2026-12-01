package dev.nightjar.mast.hook.payload.ipc

import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** A [ChannelScheduler] on one executor thread. A task that throws does not stop the thread. */
internal class ExecutorChannelScheduler(private val executor: ExecutorService) : ChannelScheduler {
    override fun execute(task: () -> Unit): Boolean = try {
        executor.execute { runSafely(task) }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private fun runSafely(task: () -> Unit) {
        try {
            task()
        } catch (_: Throwable) {
            // The channel catches its own errors. This is the last guard for the thread.
        }
    }
}

/**
 * A [CallRunner] with one daemon thread. A binder call cannot be stopped, so a call that passes its
 * time limit keeps the thread until it returns. Until then every new call returns null at once, so
 * calls never pile up behind a stuck app.
 */
internal class ThreadCallRunner(
    threadName: String,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, threadName).apply { isDaemon = true }
    },
) : CallRunner {
    private val busy = AtomicBoolean(false)

    override fun <T : Any> call(timeoutMs: Long, call: () -> T): T? {
        if (!busy.compareAndSet(false, true)) return null
        val future = try {
            executor.submit(
                Callable {
                    try {
                        call()
                    } finally {
                        busy.set(false)
                    }
                },
            )
        } catch (_: RejectedExecutionException) {
            busy.set(false)
            return null
        }
        return try {
            future.get(timeoutMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            null
        } catch (_: ExecutionException) {
            null
        } catch (_: CancellationException) {
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }
}
