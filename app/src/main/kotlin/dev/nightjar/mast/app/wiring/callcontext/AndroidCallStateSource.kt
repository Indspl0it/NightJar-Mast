package dev.nightjar.mast.app.wiring.callcontext

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import dev.nightjar.mast.core.api.security.NjLog
import java.util.concurrent.Executor

/**
 * The [CallStateSource] of the device. It uses public framework APIs only: one
 * [TelephonyCallback.CallStateListener] for each active subscription, plus one on the default
 * manager for calls without a SIM. A change of the subscriptions (a SIM was added, removed or
 * switched) adds or removes callbacks. Nothing polls: every reading is a framework callback.
 *
 * Permission: the phone state permission. A registration without it throws [SecurityException], so
 * the caller can report it. The app asks for no SMS permission and no outgoing call permission, and
 * it never reads a phone number.
 *
 * All callbacks run on one background thread.
 */
class AndroidCallStateSource(context: Context) : CallStateSource {
    private val context: Context = context.applicationContext
    private val telephony: TelephonyManager? = this.context.getSystemService(TelephonyManager::class.java)
    private val subscriptions: SubscriptionManager? = this.context.getSystemService(SubscriptionManager::class.java)

    private val handler: Handler by lazy {
        val thread = HandlerThread(THREAD_NAME)
        thread.start()
        Handler(thread.looper)
    }
    private val executor: Executor by lazy { Executor { command -> handler.post(command) } }

    override fun register(listener: (key: Int, state: CallState?) -> Unit): Registration {
        val base = telephony ?: throw IllegalStateException("No telephony service")
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Permission not granted: ${Manifest.permission.READ_PHONE_STATE}")
        }
        return Open(base, listener).also { it.open() }
    }

    /** One open registration. */
    private inner class Open(
        private val base: TelephonyManager,
        private val listener: (key: Int, state: CallState?) -> Unit,
    ) : Registration {
        private val lock = Any()
        private val callbacks = HashMap<Int, Pair<TelephonyManager, TelephonyCallback>>()
        private var closed = false
        private var subscriptionListener: SubscriptionManager.OnSubscriptionsChangedListener? = null

        fun open() {
            try {
                register(DEFAULT_KEY, base)
                sync()
            } catch (e: Exception) {
                close()
                throw e
            }
            // The listener constructor needs a Looper on its thread, so it is built on the callback
            // thread. The calls are already followed; this part only follows later SIM changes.
            handler.post { followSubscriptions() }
        }

        private fun followSubscriptions() {
            val manager = subscriptions ?: return
            try {
                val created = object : SubscriptionManager.OnSubscriptionsChangedListener() {
                    override fun onSubscriptionsChanged() {
                        try {
                            sync()
                        } catch (e: Exception) {
                            NjLog.w(TAG, "The call state of a changed SIM could not be followed.", e)
                        }
                    }
                }
                val stale = synchronized(lock) {
                    if (closed) {
                        true
                    } else {
                        subscriptionListener = created
                        false
                    }
                }
                if (!stale) manager.addOnSubscriptionsChangedListener(executor, created)
            } catch (e: Exception) {
                NjLog.w(TAG, "The SIM changes cannot be followed. The call state of the current SIMs still works.", e)
            }
        }

        private fun sync() {
            val active = activeSubscriptionIds()
            if (active == null) {
                // The list cannot be read: the call state of each SIM is unknown. Each SIM callback
                // goes, and the listener gets no reading for it. The default manager stays.
                val unknown = synchronized(lock) {
                    if (closed) return
                    callbacks.keys.filter { it != DEFAULT_KEY }
                }
                for (key in unknown) {
                    unregister(key)
                    listener(key, null)
                }
                NjLog.w(TAG, "The call state is unknown for ${unknown.size} SIM(s): the SIM list cannot be read.")
                return
            }
            val removed = synchronized(lock) {
                if (closed) return
                callbacks.keys.filter { it != DEFAULT_KEY && it !in active }
            }
            for (key in removed) {
                unregister(key)
                listener(key, null)
            }
            for (id in active) {
                val known = synchronized(lock) { id in callbacks }
                if (known) continue
                val manager: TelephonyManager? = base.createForSubscriptionId(id)
                if (manager == null) {
                    NjLog.w(TAG, "The framework gave no call state manager for one SIM; its call state stays unknown.")
                    listener(id, null)
                } else {
                    register(id, manager)
                }
            }
        }

        /**
         * The IDs of the active subscriptions, or null when the list cannot be read: the phone state
         * permission is missing or the framework refuses the read. The caller then reports the
         * call state of each SIM as unknown.
         */
        private fun activeSubscriptionIds(): Set<Int>? {
            val manager = subscriptions ?: return emptySet()
            if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
                NjLog.w(TAG, "The SIM list is not read: the phone state permission is not granted.")
                return null
            }
            val list = try {
                manager.activeSubscriptionInfoList
            } catch (e: SecurityException) {
                NjLog.w(TAG, "The SIM list is not read: the framework refused it.", e)
                return null
            } ?: return emptySet()
            return list.asSequence().map { it.subscriptionId }.filter { it >= 0 }.take(MAX_SUBSCRIPTIONS).toSet()
        }

        private fun register(key: Int, manager: TelephonyManager) {
            val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    listener(key, mapCallState(state))
                }
            }
            manager.registerTelephonyCallback(executor, callback)
            val stale = synchronized(lock) {
                if (closed) {
                    true
                } else {
                    callbacks[key] = manager to callback
                    false
                }
            }
            if (stale) manager.unregisterTelephonyCallback(callback)
        }

        private fun unregister(key: Int) {
            val entry = synchronized(lock) { callbacks.remove(key) } ?: return
            try {
                entry.first.unregisterTelephonyCallback(entry.second)
            } catch (e: Exception) {
                // Already gone.
            }
        }

        override fun close() {
            val (all, subscription) = synchronized(lock) {
                closed = true
                val copy = callbacks.values.toList()
                callbacks.clear()
                copy to subscriptionListener.also { subscriptionListener = null }
            }
            try {
                subscription?.let { subscriptions?.removeOnSubscriptionsChangedListener(it) }
            } catch (e: Exception) {
                // Already gone.
            }
            for ((manager, callback) in all) {
                try {
                    manager.unregisterTelephonyCallback(callback)
                } catch (e: Exception) {
                    // Already gone.
                }
            }
        }
    }

    private companion object {
        const val TAG: String = "CallStateSource"
        const val THREAD_NAME: String = "nj-call-state"

        /** The key of the default manager, which also covers calls without a SIM. */
        const val DEFAULT_KEY: Int = -1

        /** The most subscriptions that get a call state callback. */
        const val MAX_SUBSCRIPTIONS: Int = 16

        /** Maps a framework call state. An unknown value counts as a call. */
        fun mapCallState(state: Int): CallState = when (state) {
            TelephonyManager.CALL_STATE_IDLE -> CallState.IDLE
            TelephonyManager.CALL_STATE_RINGING -> CallState.RINGING
            else -> CallState.OFFHOOK
        }
    }
}
