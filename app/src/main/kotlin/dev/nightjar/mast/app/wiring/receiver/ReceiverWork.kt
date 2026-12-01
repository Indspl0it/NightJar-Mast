package dev.nightjar.mast.app.wiring.receiver

import android.content.BroadcastReceiver
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Runs [work] in [scope] and calls [finish] once when it ends: normally, by an error, or by
 * cancellation, also when [scope] ended before the work started. An error is logged under [tag]
 * with [what], never thrown into the scope.
 */
fun launchReceiverWork(scope: CoroutineScope, tag: String, what: String, finish: () -> Unit, work: suspend () -> Unit) {
    val job = scope.launch {
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(tag, "The work of $what failed.", e)
        }
    }
    job.invokeOnCompletion { finish() }
}

/**
 * Runs [work] in [scope] and keeps the broadcast open ([BroadcastReceiver.goAsync]) until it ends.
 * Without it Android can freeze the process right after `onReceive` returns, and a binder call or
 * a file write of the work comes late or not at all. The work must end: each binder call it makes
 * has its own request timeout. Call it only from `onReceive`.
 */
fun BroadcastReceiver.runUntilDone(scope: CoroutineScope, tag: String, what: String, work: suspend () -> Unit) {
    // Null when onReceive was called outside a broadcast (a direct call in a test).
    val pending: BroadcastReceiver.PendingResult? = goAsync()
    launchReceiverWork(scope, tag, what, finish = { pending?.finish() }, work = work)
}
