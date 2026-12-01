package dev.nightjar.mast.backend.aosp.observe

import android.app.AppOpsManager
import android.content.Context
import android.telephony.SubscriptionManager
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.merge
import java.util.concurrent.Executor

/**
 * The events that can fix the cause of a failed framework collector. A collector fails when the
 * framework refuses a read (a missing permission) or when a framework service restarts and drops
 * its callbacks. Each event below ends that state, so the provider starts the collector again.
 * There is no timer.
 */
internal object RestartSignals {

    /**
     * A permission or app-op change of this app (the user grants or revokes a phone, location, SMS
     * permission) and each subscription change (a SIM or eSIM profile is
     * added, removed or switched). The framework telephony service sends a subscription change
     * also after it restarts and the app registers again.
     */
    fun of(context: Context): Flow<Unit> = merge(
        permissionChanges(context),
        subscriptionChanges(context),
    )

    private fun permissionChanges(context: Context): Flow<Unit> = callbackFlow {
        val ops = context.getSystemService(AppOpsManager::class.java)
        if (ops == null) {
            awaitClose { }
            return@callbackFlow
        }
        val listener = AppOpsManager.OnOpChangedListener { _, _ -> trySend(Unit) }
        val watched = WATCHED_OPS.filter { op ->
            try {
                ops.startWatchingMode(op, context.packageName, listener)
                true
            } catch (e: IllegalArgumentException) {
                // The op does not exist on this Android build.
                false
            }
        }
        awaitClose { if (watched.isNotEmpty()) ops.stopWatchingMode(listener) }
    }.buffer(1, BufferOverflow.DROP_OLDEST)

    private fun subscriptionChanges(context: Context): Flow<Unit> = callbackFlow {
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
        try {
            manager.addOnSubscriptionsChangedListener(DIRECT, listener)
        } catch (e: SecurityException) {
            close()
            return@callbackFlow
        }
        awaitClose { manager.removeOnSubscriptionsChangedListener(listener) }
    }.buffer(1, BufferOverflow.DROP_OLDEST)

    /** No signal at all, for a test or a backend without the framework. */
    val NONE: Flow<Unit> = emptyFlow()

    private val DIRECT: Executor = Executor { it.run() }

    private val WATCHED_OPS: List<String> = listOf(
        AppOpsManager.OPSTR_READ_PHONE_STATE,
        AppOpsManager.OPSTR_FINE_LOCATION,
        AppOpsManager.OPSTR_COARSE_LOCATION,
        AppOpsManager.OPSTR_RECEIVE_SMS,
    )
}
