package dev.nightjar.mast.downloader.guard

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.StrictMode
import android.os.strictmode.UntaggedSocketViolation
import android.os.strictmode.Violation
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Makes every network socket that the downloader did not tag visible in debug and test builds.
 *
 * The downloader tags each of its sockets ([dev.nightjar.mast.downloader.http.TrafficStatsSocketTagger]).
 * Any other socket that sends data, from app code or from a library such as the map library,
 * breaks the promise that only the downloader opens network connections. [install] adds the
 * StrictMode untagged-socket check to the current VM policy. Each untagged socket then:
 * - goes to the system log (the StrictMode log penalty),
 * - adds one to [violations],
 * - ends the process when the guard fails on untagged sockets (the default), so that an
 *   instrumented test run fails at once with the stack of the socket.
 *
 * A release build (not debuggable) installs nothing. Local sockets (such as the socket to the
 * root bridge) are not network sockets, so the check does not apply to them.
 */
object NetworkGuard {
    /** The message of the error that ends the process. It names no address and no data. */
    internal const val VIOLATION_MESSAGE: String =
        "A network socket without the downloader tag sent data. Only the downloader may open network connections."

    private val count = AtomicLong(0)
    private val lock = Any()

    @Volatile
    private var installed = false

    @Volatile
    private var failOnUntagged = true

    /** The number of untagged sockets found since the start of the process. */
    val violations: Long
        get() = count.get()

    /** True after a successful [install]. */
    val isInstalled: Boolean
        get() = installed

    /**
     * Adds the untagged-socket check, when the app with [context] is debuggable. The app shell
     * calls it once at start. A second call changes nothing and returns true.
     *
     * @param failOnUntagged true to end the process on the first untagged socket. Use false
     *   only where a log is enough.
     * @return true when the check is on, false for a release build.
     */
    fun install(context: Context, failOnUntagged: Boolean = true): Boolean {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return install(
            debuggable = debuggable,
            failOnUntagged = failOnUntagged,
            currentPolicy = StrictMode::getVmPolicy,
            applyPolicy = StrictMode::setVmPolicy,
            executor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "nj-network-guard").apply { isDaemon = true }
            },
        )
    }

    /** [install] with the StrictMode parts given, for tests. */
    internal fun install(
        debuggable: Boolean,
        failOnUntagged: Boolean,
        currentPolicy: () -> StrictMode.VmPolicy,
        applyPolicy: (StrictMode.VmPolicy) -> Unit,
        executor: Executor,
    ): Boolean {
        if (!debuggable) return false
        synchronized(lock) {
            if (installed) return true
            this.failOnUntagged = failOnUntagged
            // Keep every check that the app set before, and add this one.
            val policy = StrictMode.VmPolicy.Builder(currentPolicy())
                .detectUntaggedSockets()
                .penaltyLog()
                .penaltyListener(executor) { violation -> onViolation(violation) }
                .build()
            applyPolicy(policy)
            installed = true
            return true
        }
    }

    private fun onViolation(violation: Violation) {
        // The listener gets the violations of every check of the policy. Only this check counts.
        if (violation !is UntaggedSocketViolation) return
        onUntaggedSocket(violation, crash = ::endProcess)
    }

    /**
     * Counts one untagged socket, then calls [crash] when the guard fails on them. StrictMode
     * already wrote the violation to the system log.
     */
    internal fun onUntaggedSocket(cause: Throwable, crash: (Throwable) -> Unit) {
        count.incrementAndGet()
        if (failOnUntagged) crash(IllegalStateException(VIOLATION_MESSAGE, cause))
    }

    /** Ends the process through the uncaught exception handler, so the crash shows the stack. */
    private fun endProcess(error: Throwable) {
        val thread = Thread.currentThread()
        val handler = thread.uncaughtExceptionHandler ?: Thread.getDefaultUncaughtExceptionHandler()
        if (handler != null) handler.uncaughtException(thread, error) else throw error
    }

    /** Clears the state between tests. The VM policy itself stays. */
    internal fun resetForTest() {
        synchronized(lock) {
            installed = false
            failOnUntagged = true
            count.set(0)
        }
    }
}
