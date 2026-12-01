package dev.nightjar.mast.hook.payload.confirm

import de.robv.android.xposed.XposedBridge
import dev.nightjar.mast.hook.payload.ipc.ControlListeners
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The confirm broker of this process, wired to Android. Policy hooks call [request]. The broker
 * receives IHookControl.release() through [ControlListeners.release].
 *
 * The request path to the app is a [ConfirmLink]. The hook channel calls [onAppConnected] with
 * the IHookSink.onConfirmRequest() sender when register() succeeds, and [onAppLost] when the app
 * connection ends: unbind, refusal, a failed call or binder death. While no app session is open
 * every request is refused ([ConfirmResult.Refused]): nobody can be asked, so the operation does
 * not run. A broker fault is the exception and passes the operation through, so a fault here
 * never breaks telephony.
 *
 * Resume before Held: the app can answer, or the connection can end, while [request] still
 * sends. The resume callback then runs before [request] returns [ConfirmResult.Held]. A policy
 * hook must therefore skip the original call when it gets Held, and must never assume that the
 * resume callback runs after that point. The callback runs exactly once in every case.
 *
 * JVM tests never load this object: they build a [ConfirmBroker] and a [ConfirmLink] with fakes.
 */
internal object ConfirmChannel {
    private val link = ConfirmLink()

    private val brokerHolder = lazy { create() }
    private val broker: ConfirmBroker by brokerHolder

    /** See [ConfirmBroker.request]. Never throws: a broker fault passes the operation through. */
    fun request(
        kind: Int,
        details: ByteArray,
        timeoutDefault: TimeoutDefault,
        resume: (ConfirmOutcome) -> Unit,
    ): ConfirmResult = try {
        broker.request(kind, details, timeoutDefault, resume)
    } catch (_: Throwable) {
        ConfirmResult.Passed(ConfirmOutcome.PASSED_ERROR)
    }

    /** A new app session sends confirm requests through [send]. Never throws. */
    fun onAppConnected(send: ConfirmTransport) {
        try {
            link.open(send)
        } catch (_: Throwable) {
            // Without a session every request passes through.
        }
    }

    /**
     * The app session ended. New requests are refused, and every held operation that the user did
     * not allow yet is refused. Never throws. A broker that no request created yet holds nothing,
     * so it is not created here.
     */
    fun onAppLost() {
        try {
            link.close()
            if (brokerHolder.isInitialized()) broker.onAppLost()
        } catch (_: Throwable) {
            // The timeouts still end every hold.
        }
    }

    private fun create(): ConfirmBroker {
        val executor = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "nj-hook-confirm").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }.apply { removeOnCancelPolicy = true }
        val timer = ExecutorConfirmTimer(executor)
        val created = ConfirmBroker(
            transport = link::transport,
            timer = timer,
            log = ::logToXposed,
        )
        ControlListeners.release = { confirmId, allow -> created.release(confirmId, allow) }
        return created
    }

    private fun logToXposed(message: String) {
        try {
            XposedBridge.log("NightJar hook: $message")
        } catch (_: Throwable) {
            // Logging is best effort.
        }
    }
}

/** A [ConfirmTimer] on one scheduled executor thread. A task that throws does not stop the thread. */
internal class ExecutorConfirmTimer(private val executor: ScheduledExecutorService) : ConfirmTimer {
    override fun schedule(delayMs: Long, task: () -> Unit): ConfirmCancel? = try {
        val future = executor.schedule(
            {
                try {
                    task()
                } catch (_: Throwable) {
                    // The broker guards its own tasks. This keeps the thread alive in any case.
                }
            },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
        ConfirmCancel { future.cancel(false) }
    } catch (_: Throwable) {
        null
    }
}
