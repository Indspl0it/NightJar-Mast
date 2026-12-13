package dev.nightjar.mast.app.wiring.radioactions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.enforcement.actions.forwarding_revert.ForwardingPort
import dev.nightjar.mast.enforcement.mechanisms.PhoneReadiness
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * The call forwarding of the forwarding revert.
 *
 * - Read: the call forwarding indicator of the framework for the subscription of the slot. The
 *   framework sends the current value at once after the callback is registered.
 * - Erase: the fixed MMI code `##21#` for the subscription of the slot, through the root binder
 *   helper (`handlePinMmiForSubscriber` as uid 0). No caller text reaches the phone service.
 */
class FrameworkForwardingPort(
    private val context: Context,
    private val invoker: RootBinderInvoker,
) : ForwardingPort {

    override suspend fun isForwarding(slot: Int): Boolean? {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The forwarding state is not read: the phone state permission is not granted.")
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
        return withTimeoutOrNull(READ_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val done = AtomicBoolean(false)
                val callback = object : TelephonyCallback(), TelephonyCallback.CallForwardingIndicatorListener {
                    override fun onCallForwardingIndicatorChanged(active: Boolean) {
                        if (!done.compareAndSet(false, true)) return
                        manager.unregisterTelephonyCallback(this)
                        continuation.resume(active)
                    }
                }
                try {
                    manager.registerTelephonyCallback(DIRECT, callback)
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                    NjLog.w(TAG, "The forwarding indicator cannot be read (${e::class.java.simpleName}).")
                    if (done.compareAndSet(false, true)) continuation.resume(null)
                    return@suspendCancellableCoroutine
                }
                continuation.invokeOnCancellation { manager.unregisterTelephonyCallback(callback) }
            }
        }
    }

    override fun indicatorChanges(slot: Int): Flow<Boolean> = callbackFlow {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The forwarding indicator is not watched: the phone state permission is not granted.")
            close()
            return@callbackFlow
        }
        val subId = try {
            context.getSystemService(SubscriptionManager::class.java)
                ?.getActiveSubscriptionInfoForSimSlotIndex(slot)?.subscriptionId
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The subscription of SIM $slot cannot be read (${e::class.java.simpleName}).")
            null
        }
        val manager = subId?.let { context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(it) }
        if (manager == null) {
            close()
            return@callbackFlow
        }
        // The framework sends the current value at once, then each change.
        val callback = object : TelephonyCallback(), TelephonyCallback.CallForwardingIndicatorListener {
            override fun onCallForwardingIndicatorChanged(active: Boolean) {
                trySend(active)
            }
        }
        try {
            manager.registerTelephonyCallback(DIRECT, callback)
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            NjLog.w(TAG, "The forwarding indicator cannot be watched (${e::class.java.simpleName}).")
            close()
            return@callbackFlow
        }
        awaitClose {
            try {
                manager.unregisterTelephonyCallback(callback)
            } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                // The telephony process is gone. Nothing to release.
            }
        }
    }.conflate()

    override suspend fun erase(slot: Int): ControlResult = when (val result = invoker.call(RootBinderRequest.EraseForwarding(slot))) {
        is RootBinderResult.BoolValue ->
            if (result.value) ControlResult.Done(null) else ControlResult.Failed("the phone did not take the MMI code")
        RootBinderResult.Done -> ControlResult.Done(null)
        is RootBinderResult.LongValue, is RootBinderResult.Specs, is RootBinderResult.Text -> ControlResult.Failed("unexpected answer")
        is RootBinderResult.Unavailable ->
            if (PhoneReadiness.isNotReady(result) && !result.mayHaveRun) {
                ControlResult.Refused(RefuseReason.NOT_AVAILABLE, PhoneReadiness.DETAIL)
            } else if (result.mayHaveRun) {
                ControlResult.Failed("the MMI call may have run: ${result.reason}")
            } else {
                ControlResult.Refused(RefuseReason.NOT_AVAILABLE, result.reason)
            }
    }

    private companion object {
        const val TAG = "NjForwarding"
        const val READ_TIMEOUT_MS = 3_000L

        /** Runs the callback on the binder thread. */
        val DIRECT = Executor { it.run() }
    }
}
