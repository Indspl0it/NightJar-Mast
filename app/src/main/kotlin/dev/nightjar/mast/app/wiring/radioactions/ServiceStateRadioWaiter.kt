package dev.nightjar.mast.app.wiring.radioactions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RadioStateWaiter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Waits for the radio power state of a SIM slot from the service state events of the phone
 * ([TelephonyCallback.ServiceStateListener]). There is no polling. The framework sends the current
 * state at once after the callback is registered, then each change. The radio is off when the
 * service state is [ServiceState.STATE_POWER_OFF].
 *
 * The wait ends at the request timeout. When the events are not available (no subscription for the
 * slot, or the callback is refused), the answer is null and the caller reads the radio state once.
 */
class ServiceStateRadioWaiter(private val context: Context) : RadioStateWaiter {

    override suspend fun awaitRadio(slot: Int, on: Boolean, timeoutMs: Long): Boolean? {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The radio state is not watched: the phone state permission is not granted.")
            return null
        }
        val subId = try {
            context.getSystemService(SubscriptionManager::class.java)
                ?.getActiveSubscriptionInfoForSimSlotIndex(slot)?.subscriptionId
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The subscription of SIM $slot cannot be read (${e::class.java.simpleName}).")
            null
        } ?: return null
        val manager = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(subId) ?: return null
        // A wait that ends at the timeout gives the last state that was seen, or null when none came.
        // The callback writes it on a binder thread and the caller reads it on its own thread.
        val last = AtomicReference<Boolean?>(null)
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val done = AtomicBoolean(false)
                val callback = object : TelephonyCallback(), TelephonyCallback.ServiceStateListener {
                    override fun onServiceStateChanged(serviceState: ServiceState) {
                        val radioOn = serviceState.state != ServiceState.STATE_POWER_OFF
                        last.set(radioOn)
                        if (radioOn != on || !done.compareAndSet(false, true)) return
                        manager.unregisterTelephonyCallback(this)
                        continuation.resume(Unit)
                    }
                }
                try {
                    manager.registerTelephonyCallback(DIRECT, callback)
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                    NjLog.w(TAG, "The service state cannot be watched (${e::class.java.simpleName}).")
                    if (done.compareAndSet(false, true)) continuation.resume(Unit)
                    return@suspendCancellableCoroutine
                }
                continuation.invokeOnCancellation { manager.unregisterTelephonyCallback(callback) }
            }
        }
        return last.get()
    }

    private companion object {
        const val TAG: String = "NjRadioWaiter"
        val DIRECT: Executor = Executor { it.run() }
    }
}
