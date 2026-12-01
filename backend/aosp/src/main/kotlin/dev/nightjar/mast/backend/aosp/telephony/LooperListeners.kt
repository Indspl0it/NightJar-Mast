package dev.nightjar.mast.backend.aosp.telephony

import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionManager
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** The longest wait for a listener built on the main thread. */
private const val BUILD_TIMEOUT_MS = 5_000L

/**
 * Builds a subscription change listener that calls [onChanged].
 *
 * The public listener constructor needs a Looper on the calling thread. Flows collect on pool
 * threads without one, so the listener is built on the main thread when the calling thread has no
 * Looper, waiting at most 5 seconds. Returns null when it cannot be built; the caller then treats
 * the listener as not available.
 */
internal fun subscriptionsChangedListener(onChanged: () -> Unit): SubscriptionManager.OnSubscriptionsChangedListener? {
    val build = Callable<SubscriptionManager.OnSubscriptionsChangedListener> {
        object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                onChanged()
            }
        }
    }
    return try {
        if (Looper.myLooper() != null) {
            build.call()
        } else {
            val task = FutureTask(build)
            if (!Handler(Looper.getMainLooper()).post(task)) return null
            try {
                task.get(BUILD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                task.cancel(false)
                null
            }
        }
    } catch (e: ExecutionException) {
        null
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (e: RuntimeException) {
        null
    }
}
