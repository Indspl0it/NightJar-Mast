package dev.nightjar.mast.backend.aosp.carrier

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.PersistableBundle
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import dev.nightjar.mast.backend.aosp.nfw.HookFreeAccess
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One carrier configuration of one SIM slot, after a config-changed callback.
 *
 * @property slot The logical SIM slot.
 * @property subscriptionId The subscription, or null when the slot has no active subscription (the
 *   SIM was removed). Then [values] is empty.
 * @property carrierId The carrier ID of the framework, or null when it is not known.
 * @property values The raw configuration values by key. They never leave the backend: the collector
 *   turns them into privacy-safe text at once.
 */
internal data class CarrierConfigUpdate(
    val slot: Int,
    val subscriptionId: Int?,
    val carrierId: Int?,
    val values: Map<String, Any?>,
)

/** A framework source of carrier configuration changes. */
internal interface CarrierConfigSource {
    /**
     * [HookFreeAccess.EXPOSED] after the framework gave a configuration, [HookFreeAccess.NOT_EXPOSED]
     * without the phone state permission, and [HookFreeAccess.UNKNOWN] before the first one.
     */
    suspend fun probe(): HookFreeAccess

    /** The configuration of a slot after each change, in the order the framework reports them. */
    fun updates(): Flow<CarrierConfigUpdate>
}

/**
 * Reads carrier configuration changes with the config-change listener of `CarrierConfigManager`
 * (the listener form of the config-changed broadcast), and reads the new configuration of the slot
 * on one background thread. It only reads: it never changes a configuration.
 */
internal class AndroidCarrierConfigSource(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CarrierConfigSource {
    private val delivered = AtomicBoolean(false)
    private val drops = AtomicLong(0)

    /** The updates dropped because the collector did not take them fast enough. */
    val dropped: Long
        get() = drops.get()

    /**
     * [HookFreeAccess.EXPOSED] when a configuration was delivered, or when the configuration of an
     * active subscription can be read now. With no active subscription (no SIM) it stays unknown:
     * nothing proves the read works.
     */
    override suspend fun probe(): HookFreeAccess = when {
        !hasPermission() -> HookFreeAccess.NOT_EXPOSED
        delivered.get() -> HookFreeAccess.EXPOSED
        withContext(ioDispatcher) { readsAnActiveConfig() } -> HookFreeAccess.EXPOSED
        else -> HookFreeAccess.UNKNOWN
    }

    /** True when the configuration of one active subscription can be read. */
    private fun readsAnActiveConfig(): Boolean {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The carrier configuration is not probed: the phone state permission is not granted.")
            return false
        }
        val manager = context.getSystemService(CarrierConfigManager::class.java) ?: return false
        val subscriptions = context.getSystemService(SubscriptionManager::class.java) ?: return false
        val list = try {
            subscriptions.activeSubscriptionInfoList
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The carrier configuration is not probed: the system refused the SIM list.", e)
            return false
        }
        val ids = list.orEmpty()
            .take(MAX_PROBED_SUBSCRIPTIONS)
            .map { it.subscriptionId }
            .filter { SubscriptionManager.isValidSubscriptionId(it) }
        return ids.any { read(manager, it) != null }
    }

    override fun updates(): Flow<CarrierConfigUpdate> = callbackFlow {
        val manager = context.getSystemService(CarrierConfigManager::class.java)
        if (!hasPermission() || manager == null) {
            close()
            return@callbackFlow
        }
        val thread = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, THREAD_NAME).apply { isDaemon = true } }
        val listener = CarrierConfigManager.CarrierConfigChangeListener { slot, subscriptionId, carrierId, _ ->
            if (slot < 0) return@CarrierConfigChangeListener
            val active = subscriptionId.takeIf { SubscriptionManager.isValidSubscriptionId(it) }
            val values = active?.let { read(manager, it) }
            if (active != null && values == null) return@CarrierConfigChangeListener
            delivered.set(true)
            val update = CarrierConfigUpdate(
                slot = slot,
                subscriptionId = active,
                carrierId = carrierId.takeIf { it != TelephonyManager.UNKNOWN_CARRIER_ID },
                values = values.orEmpty(),
            )
            if (trySend(update).isFailure) drops.incrementAndGet()
        }
        val executor: Executor = thread
        try {
            manager.registerCarrierConfigChangeListener(executor, listener)
        } catch (e: RuntimeException) {
            thread.shutdown()
            close(e)
            return@callbackFlow
        }
        awaitClose {
            try {
                manager.unregisterCarrierConfigChangeListener(listener)
            } catch (_: RuntimeException) {
                // Not registered any more: nothing to release.
            }
            thread.shutdown()
        }
    }.buffer(BUFFER_CAPACITY)

    private fun hasPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    /** The values of the configuration of [subscriptionId], or null when it cannot be read. */
    private fun read(manager: CarrierConfigManager, subscriptionId: Int): Map<String, Any?>? {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The carrier configuration is not read: the phone state permission is not granted.")
            return null
        }
        return try {
            // The replacement getConfigForSubId(int, String...) needs API 35; minSdk is 34.
            @Suppress("DEPRECATION")
            val bundle = manager.getConfigForSubId(subscriptionId)
            bundle?.let(::valuesOf)
        } catch (e: RuntimeException) {
            NjLog.w(TAG, "The carrier configuration of a SIM was refused or failed.", e)
            null
        }
    }

    @Suppress("DEPRECATION") // The typed getters need the type of each key, which a bundle does not say.
    private fun valuesOf(bundle: PersistableBundle): Map<String, Any?> =
        bundle.keySet().take(CarrierConfigDiff.MAX_KEYS * 2).associateWith { key ->
            when (val value = bundle.get(key)) {
                is PersistableBundle -> canonical(value, 1)
                else -> value
            }
        }

    /**
     * A nested bundle as one text with its keys in order, so that a change of a nested value
     * changes the text (and so its hash). Deeper than [MAX_DEPTH] levels, only the keys count.
     */
    @Suppress("DEPRECATION")
    private fun canonical(bundle: PersistableBundle, depth: Int): String =
        bundle.keySet().sorted().joinToString(",", "{", "}") { key ->
            val text = when (val value = bundle.get(key)) {
                is PersistableBundle -> if (depth < MAX_DEPTH) canonical(value, depth + 1) else "{}"
                null -> ""
                else -> CarrierConfigDiff.textOf(value)
            }
            "$key=$text"
        }

    private companion object {
        const val TAG: String = "AndroidCarrierConfigSource"
        const val THREAD_NAME: String = "NightJarCarrierConfig"
        const val BUFFER_CAPACITY: Int = 16
        const val MAX_DEPTH: Int = 4
        const val MAX_PROBED_SUBSCRIPTIONS: Int = 4
    }
}
