package dev.nightjar.mast.app.wiring.detectioninputs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionManager
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * The events that say the carrier privileges, the SIM set or the installed apps may have changed.
 * Each one is an Android callback or broadcast; none is a timer. A reader that needs to look again
 * (the carrier app inventory) runs on each value.
 */
internal object TelephonyChangeEvents {
    private const val TAG = "TelephonyChanges"

    // Protected broadcasts of the phone service. The names are the platform's own actions.
    private const val ACTION_SIM_CARD_STATE_CHANGED = "android.telephony.action.SIM_CARD_STATE_CHANGED"
    private const val ACTION_SIM_APPLICATION_STATE_CHANGED = "android.telephony.action.SIM_APPLICATION_STATE_CHANGED"
    private const val ACTION_SIM_STATE_CHANGED = "android.intent.action.SIM_STATE_CHANGED"
    private const val EXTRA_SIM_STATE = "ss"
    private const val SIM_STATE_LOADED = "LOADED"

    /**
     * One value at start and one value at each change: the carrier privileges of a SIM, the
     * subscription list, the installed packages, and each [ResumeSignal] event.
     */
    fun carrierInventory(context: Context, resume: ResumeSignal): Flow<Unit> = merge(
        resume.generation.map { },
        carrierPrivileges(context),
        subscriptions(context),
        packages(context),
    )

    /**
     * One value each time the carrier privileges of a SIM may have changed. The privilege callback
     * of the phone service is a system API that an app cannot use, so this follows the public
     * broadcasts that come with it: the carrier configuration changes, and the SIM card and SIM
     * application states change. The carrier privileges come from the rules on the SIM, so a
     * change of the SIM or its configuration is the event that can change them. A change of the
     * rules on a SIM that stays in place, with no other broadcast, is not seen until the next event
     * of the set.
     */
    fun carrierPrivileges(context: Context): Flow<Unit> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(CarrierConfigManager.ACTION_CARRIER_CONFIG_CHANGED)
            addAction(ACTION_SIM_CARD_STATE_CHANGED)
            addAction(ACTION_SIM_APPLICATION_STATE_CHANGED)
        }
        val registered = try {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            true
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The SIM change broadcasts are not allowed.", e)
            false
        }
        awaitClose {
            if (registered) context.unregisterReceiver(receiver)
        }
    }

    /**
     * One value each time a SIM reaches the LOADED state. The phone service sends this broadcast
     * when it has read the files of the SIM, so it is the event after which the SIM files can be
     * read. Other SIM states give no value.
     */
    fun simLoaded(context: Context): Flow<Unit> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.getStringExtra(EXTRA_SIM_STATE) == SIM_STATE_LOADED) trySend(Unit)
            }
        }
        val registered = try {
            context.registerReceiver(receiver, IntentFilter(ACTION_SIM_STATE_CHANGED), Context.RECEIVER_NOT_EXPORTED)
            true
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The SIM state broadcast is not allowed.", e)
            false
        }
        awaitClose {
            if (registered) context.unregisterReceiver(receiver)
        }
    }

    /** One value each time the subscription list changes (a SIM goes in or out, an eSIM profile changes). */
    fun subscriptions(context: Context): Flow<Unit> = callbackFlow {
        val manager = context.getSystemService(SubscriptionManager::class.java)
        if (manager == null) {
            awaitClose { }
            return@callbackFlow
        }
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                trySend(Unit)
            }
        }
        val registered = try {
            manager.addOnSubscriptionsChangedListener(context.mainExecutor, listener)
            true
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The subscription listener is not allowed.", e)
            false
        }
        awaitClose {
            if (registered) manager.removeOnSubscriptionsChangedListener(listener)
        }
    }

    /** One value each time the phone clock or the time zone changes. */
    fun clockChanges(context: Context): Flow<Unit> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        awaitClose { context.unregisterReceiver(receiver) }
    }

    /** One value each time an app is added, removed or replaced. */
    fun packages(context: Context): Flow<Unit> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        awaitClose { context.unregisterReceiver(receiver) }
    }
}
