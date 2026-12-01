package dev.nightjar.mast.backend.aosp.sim

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.provider.Settings
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import dev.nightjar.mast.backend.aosp.telephony.subscriptionsChangedListener
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * [SimStateSource] on the public telephony framework, without hooks.
 *
 * Change triggers: the subscription listener (it also fires once at registration), the SIM state
 * broadcasts, the multi-SIM configuration broadcast and the airplane mode broadcast. The
 * multi-SIM configuration broadcast also gives the new slot count, which confirms that a slot
 * went away. The card and
 * application state broadcasts reach the app only with the privileged phone-state permission.
 * Without it the subscription listener still covers insertion, removal and eSIM profile switches.
 *
 * The ICCID comes from `SubscriptionInfo.getIccId()`. Without the privileged phone-state
 * permission the framework returns an empty string, and the collector then compares SIMs by
 * subscription id and home network instead.
 */
internal class AndroidSimStateSource(private val context: Context) : SimStateSource {

    private val telephony: TelephonyManager? = context.getSystemService(TelephonyManager::class.java)
    private val subscriptions: SubscriptionManager? = context.getSystemService(SubscriptionManager::class.java)

    /** Slot count from the last multi-SIM configuration broadcast, or -1 before the first one. */
    private val confirmedSlotCount = AtomicInteger(-1)

    override fun changes(): Flow<SimTrigger> = callbackFlow {
        val listener = subscriptionsChangedListener { trySend(SimTrigger.CHANGE) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent != null && intent.action == TelephonyManager.ACTION_MULTI_SIM_CONFIG_CHANGED) {
                    val count = intent.getIntExtra(TelephonyManager.EXTRA_ACTIVE_SIM_SUPPORTED_COUNT, -1)
                    if (count in 0..MAX_SLOTS) confirmedSlotCount.set(count)
                }
                trySend(SimTrigger.CHANGE)
            }
        }
        // trySend never blocks, so the callbacks may run on the calling binder thread.
        val direct = Executor { it.run() }
        val manager = subscriptions
        val listening = try {
            if (manager != null && listener != null) {
                manager.addOnSubscriptionsChangedListener(direct, listener)
                true
            } else {
                false
            }
        } catch (e: SecurityException) {
            false
        }
        val filter = IntentFilter().apply { TRIGGER_ACTIONS.forEach { addAction(it) } }
        val receiving = try {
            // Only the system sends these broadcasts, so the receiver is not exported.
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            true
        } catch (e: SecurityException) {
            false
        }
        if (!listening && !receiving) trySend(SimTrigger.UNAVAILABLE)
        awaitClose {
            if (listening && listener != null) manager?.removeOnSubscriptionsChangedListener(listener)
            if (receiving) {
                try {
                    context.unregisterReceiver(receiver)
                } catch (e: IllegalArgumentException) {
                    // Already unregistered: nothing to release.
                }
            }
        }
    }.buffer(Channel.CONFLATED)

    override fun read(): SimRead {
        val telephony = telephony ?: return SimRead.Failed("telephony service not available")
        val subscriptions = subscriptions ?: return SimRead.Failed("subscription service not available")
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return SimRead.PermissionDenied
        }
        return try {
            val airplaneMode =
                Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
            val slotCount = telephony.activeModemCount.coerceIn(0, MAX_SLOTS)
            val active: List<SubscriptionInfo> = subscriptions.activeSubscriptionInfoList.orEmpty()
            SimRead.Slots(
                slots = (0 until slotCount).map { slot ->
                    // Normally one subscription per logical slot. Take the lowest id if the list
                    // ever holds more, so the choice is stable between reads.
                    val info = active.filter { it.simSlotIndex == slot }.minByOrNull { it.subscriptionId }
                    slotReading(
                        slot = slot,
                        simState = telephony.getSimState(slot),
                        airplaneMode = airplaneMode,
                        subscriptionId = info?.subscriptionId,
                        iccid = info?.iccId,
                        embedded = info?.isEmbedded ?: false,
                        mcc = info?.mccString,
                        mnc = info?.mncString,
                    )
                },
                confirmedSlotCount = confirmedSlotCount.get().takeIf { it >= 0 },
            )
        } catch (e: SecurityException) {
            SimRead.PermissionDenied
        } catch (e: IllegalStateException) {
            // The telephony process is not available, for example while it restarts.
            SimRead.Failed("telephony state not available")
        }
    }

    private companion object {
        /** More slots than any device has. Guards against a broken modem count. */
        const val MAX_SLOTS = 8

        val TRIGGER_ACTIONS: List<String> = listOf(
            "android.intent.action.SIM_STATE_CHANGED",
            "android.telephony.action.SIM_CARD_STATE_CHANGED",
            "android.telephony.action.SIM_APPLICATION_STATE_CHANGED",
            TelephonyManager.ACTION_MULTI_SIM_CONFIG_CHANGED,
            Intent.ACTION_AIRPLANE_MODE_CHANGED,
        )
    }
}
