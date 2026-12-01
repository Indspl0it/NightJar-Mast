package dev.nightjar.mast.backend.iradio3.policy

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.lang.reflect.InvocationTargetException

/**
 * Reads and changes the radio interface 3.0 phone preferences on the telephony manager.
 *
 * The methods are system APIs that the public SDK does not hold, so each one is called by
 * reflection. An exception inside the framework call is thrown as it is, so the caller can map
 * its class to a result. A per-SIM preference uses the telephony manager of the subscription in
 * the SIM slot.
 */
public class TelephonyHal3PolicySurface(context: Context) : Hal3PolicySurface {
    private val appContext: Context = context.applicationContext

    override fun read(preference: Hal3Preference, sim: SimSlot): Boolean {
        val manager = managerFor(preference, sim)
        val method = TelephonyManager::class.java.getMethod(preference.getter)
        val answer = invoke { method.invoke(manager) }
        return answer as? Boolean ?: throw IllegalStateException("The getter did not return a boolean")
    }

    override fun write(preference: Hal3Preference, sim: SimSlot, enabled: Boolean) {
        val manager = managerFor(preference, sim)
        val method = TelephonyManager::class.java.getMethod(preference.setter, Boolean::class.javaPrimitiveType)
        invoke { method.invoke(manager, enabled) }
    }

    private fun managerFor(preference: Hal3Preference, sim: SimSlot): TelephonyManager {
        val manager = appContext.getSystemService(TelephonyManager::class.java)
            ?: throw IllegalStateException("No telephony service")
        if (!preference.perSim) return manager
        val subscriptionId = subscriptionOf(sim)
        if (subscriptionId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            throw IllegalStateException("No active subscription in the SIM slot")
        }
        return manager.createForSubscriptionId(subscriptionId)
    }

    // The privileged install holds the phone-state permission. Without it the call throws a
    // SecurityException, which the caller maps to "not available".
    private fun subscriptionOf(sim: SimSlot): Int {
        if (sim.isDevice) return SubscriptionManager.getDefaultDataSubscriptionId()
        val subscriptions = appContext.getSystemService(SubscriptionManager::class.java)
            ?: throw IllegalStateException("No subscription service")
        return slotSubscriptionOf(subscriptions, sim.index)
    }

    // The lint check of a missing permission wants the refusal handled at the call, so the call has
    // its own method. A refusal after the check above is the same "not available" for the caller.
    private fun slotSubscriptionOf(subscriptions: SubscriptionManager, slotIndex: Int): Int {
        if (appContext.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            try {
                return subscriptions.getActiveSubscriptionInfoForSimSlotIndex(slotIndex)?.subscriptionId
                    ?: SubscriptionManager.INVALID_SUBSCRIPTION_ID
            } catch (e: SecurityException) {
                NjLog.w(TAG, "The SIM slot cannot be read: the system refused the phone state permission.", e)
                throw e
            }
        }
        NjLog.w(TAG, "The SIM slot cannot be read: the phone state permission is not granted.")
        throw SecurityException("The phone state permission is not granted")
    }

    private companion object {
        const val TAG: String = "TelephonyHal3PolicySurface"
    }

    private inline fun invoke(call: () -> Any?): Any? = try {
        call()
    } catch (e: InvocationTargetException) {
        val cause = e.targetException
        throw if (cause is Exception) cause else e
    }
}
