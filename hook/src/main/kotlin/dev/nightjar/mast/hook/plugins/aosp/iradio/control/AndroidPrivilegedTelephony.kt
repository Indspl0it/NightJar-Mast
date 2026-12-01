package dev.nightjar.mast.hook.plugins.aosp.iradio.control

import android.content.Context
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import dev.nightjar.mast.hook.payload.ipc.HostContext
import java.lang.reflect.InvocationTargetException

/**
 * [PrivilegedTelephony] through the TelephonyManager of the phone process. The phone process holds
 * the privileged permissions. The security calls are system APIs, so every call goes through
 * reflection, and a missing method counts as unsupported.
 */
internal class AndroidPrivilegedTelephony(private val manager: TelephonyManager) : PrivilegedTelephony {
    override fun allowedNetworkTypes(slot: Int, reason: Int): Long =
        call(forSlot(slot), "getAllowedNetworkTypesForReason", arrayOf(Int::class.javaPrimitiveType!!), reason) as? Long
            ?: throw TelephonyCallException(unsupported = false, "no_value")

    override fun setAllowedNetworkTypes(slot: Int, reason: Int, bitmask: Long) {
        call(
            forSlot(slot),
            "setAllowedNetworkTypesForReason",
            arrayOf(Int::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!),
            reason,
            bitmask,
        )
    }

    override fun nullCipherAllowed(): Boolean = readBoolean("isNullCipherAndIntegrityPreferenceEnabled")

    override fun setNullCipherAllowed(allowed: Boolean) = writeBoolean("setNullCipherAndIntegrityEnabled", allowed)

    override fun identifierDisclosureNotifications(): Boolean =
        readBoolean("isCellularIdentifierDisclosureNotificationsEnabled")

    override fun setIdentifierDisclosureNotifications(on: Boolean) =
        writeBoolean("setEnableCellularIdentifierDisclosureNotifications", on)

    override fun nullCipherNotifications(): Boolean = readBoolean("isNullCipherNotificationsEnabled")

    override fun setNullCipherNotifications(on: Boolean) = writeBoolean("setNullCipherNotificationsEnabled", on)

    private fun readBoolean(name: String): Boolean =
        call(manager, name, emptyArray()) as? Boolean ?: throw TelephonyCallException(unsupported = false, "no_value")

    private fun writeBoolean(name: String, value: Boolean) {
        call(manager, name, arrayOf(Boolean::class.javaPrimitiveType!!), value)
    }

    private fun forSlot(slot: Int): TelephonyManager {
        val subId = try {
            SubscriptionManager.getSubscriptionId(slot)
        } catch (e: Exception) {
            throw TelephonyCallException(unsupported = false, "no_subscription")
        }
        if (!SubscriptionManager.isValidSubscriptionId(subId)) throw TelephonyCallException(unsupported = false, "no_subscription")
        return manager.createForSubscriptionId(subId)
    }

    private fun call(target: TelephonyManager, name: String, types: Array<Class<*>>, vararg args: Any): Any? {
        val method = try {
            TelephonyManager::class.java.getMethod(name, *types)
        } catch (_: NoSuchMethodException) {
            throw TelephonyCallException(unsupported = true, "no_method")
        }
        return try {
            method.invoke(target, *args)
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            // The framework throws UnsupportedOperationException when the modem or HAL lacks it.
            if (cause is UnsupportedOperationException) throw TelephonyCallException(unsupported = true, "modem_unsupported")
            throw TelephonyCallException(unsupported = false, cause?.javaClass?.simpleName ?: "failed")
        } catch (e: ReflectiveOperationException) {
            throw TelephonyCallException(unsupported = false, e.javaClass.simpleName)
        }
    }

    companion object {
        /** The port of this process, or null when no context or TelephonyManager is found. */
        fun inThisProcess(): PrivilegedTelephony? {
            val context = HostContext.find() ?: return null
            val manager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return null
            return AndroidPrivilegedTelephony(manager)
        }
    }
}
