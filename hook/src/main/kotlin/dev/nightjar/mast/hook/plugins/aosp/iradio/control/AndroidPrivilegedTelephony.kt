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
internal class AndroidPrivilegedTelephony(
    private val manager: TelephonyManager,
    /** The class loader of the phone process, which holds the telephony classes (PhoneFactory). */
    private val loader: ClassLoader? = null,
) : PrivilegedTelephony {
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

    override fun subscriptionOf(slot: Int): Int = activeSubId(slot)

    override fun phoneObjectMask(slot: Int, reason: Int): Long? {
        val phone = phoneOf(slot) ?: return null
        return try {
            phone.javaClass.getMethod("getAllowedNetworkTypes", Int::class.javaPrimitiveType!!).invoke(phone, reason) as? Long
        } catch (_: ReflectiveOperationException) {
            null
        }
    }

    override fun allowedTypesLoaded(slot: Int): Boolean? {
        val phone = phoneOf(slot) ?: return null
        var type: Class<*>? = phone.javaClass
        while (type != null) {
            val field = try {
                type.getDeclaredField(LOADED_FIELD)
            } catch (_: NoSuchFieldException) {
                null
            }
            if (field != null) {
                return try {
                    field.isAccessible = true
                    field.getBoolean(phone)
                } catch (_: ReflectiveOperationException) {
                    null
                } catch (_: RuntimeException) {
                    null
                }
            }
            type = type.superclass
        }
        return null
    }

    /** The phone object of [slot] (the phone ID is the slot index), or null when it cannot be found. */
    private fun phoneOf(slot: Int): Any? = try {
        Class.forName(PHONE_FACTORY, false, loader ?: javaClass.classLoader)
            .getMethod("getPhone", Int::class.javaPrimitiveType!!)
            .invoke(null, slot)
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: LinkageError) {
        null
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

    /** The TelephonyManager of the active subscription of [slot], looked up at each call. */
    private fun forSlot(slot: Int): TelephonyManager = manager.createForSubscriptionId(activeSubId(slot))

    /**
     * The active subscription ID of [slot] now. The ID is not the slot index (a phone with SIMs in
     * slots 0 and 1 can have IDs 1 and 4), and it changes when a SIM or eSIM profile changes, so it
     * is never kept.
     */
    private fun activeSubId(slot: Int): Int {
        val subId = try {
            SubscriptionManager.getSubscriptionId(slot)
        } catch (e: Exception) {
            throw TelephonyCallException(unsupported = false, "no_subscription")
        }
        if (!SubscriptionManager.isValidSubscriptionId(subId)) throw TelephonyCallException(unsupported = false, "no_subscription")
        return subId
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
        private const val PHONE_FACTORY = "com.android.internal.telephony.PhoneFactory"

        /** Android's flag of a phone object that has loaded the SIM's allowed network types from its database. */
        private const val LOADED_FIELD = "mIsAllowedNetworkTypesLoadedFromDb"

        /** The port of this process, or null when no context or TelephonyManager is found. */
        fun inThisProcess(): PrivilegedTelephony? {
            val context = HostContext.find() ?: return null
            val manager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return null
            return AndroidPrivilegedTelephony(manager, context.classLoader)
        }
    }
}
