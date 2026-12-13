package dev.nightjar.mast.app.wiring.bringup

import dev.nightjar.mast.bridge.watchdog.BridgeStartGate
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Suspends until the start gate of the bridge is open. When it is closed, [requestCheck] asks for
 * the start-up check of the bridge binary first (the watchdog runs it once per process). The wait
 * takes no thread and ends on the event that opens the gate, never on a timer. A cancelled wait
 * (the client stops) removes itself from the gate.
 */
suspend fun BridgeStartGate.awaitOpen(requestCheck: () -> Unit) {
    if (isOpen) return
    requestCheck()
    suspendCancellableCoroutine { continuation ->
        val cancel = whenOpen { continuation.resume(Unit) }
        continuation.invokeOnCancellation { cancel() }
    }
}
