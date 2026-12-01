package dev.nightjar.mast.backend.iradio3.probe

import android.content.Context
import android.telephony.TelephonyManager
import java.lang.reflect.InvocationTargetException

/**
 * Reads the security APIs on the telephony manager of the default subscription.
 *
 * The APIs are system APIs that the public SDK does not hold, so each one is called by
 * reflection. A method that is missing, or that the hidden-API policy hides, throws
 * [NoSuchMethodException]. An exception inside the framework call is thrown as it is, so the
 * probe records its class. The class reads only: it never calls a setter.
 */
public class TelephonyHal3Surface(context: Context) : Hal3ApiSurface {
    private val telephony: TelephonyManager? = context.applicationContext.getSystemService(TelephonyManager::class.java)

    override fun networkHalVersion(): Pair<Int, Int>? = try {
        val manager = telephony
        if (manager == null) {
            null
        } else {
            val method = TelephonyManager::class.java.getMethod(GET_HAL_VERSION, Int::class.javaPrimitiveType)
            val pair = method.invoke(manager, HAL_SERVICE_NETWORK) as? android.util.Pair<*, *>
            val major = pair?.first as? Int
            val minor = pair?.second as? Int
            // Negative values mean "unknown" or "not supported" in the framework.
            if (major == null || minor == null || major < 0 || minor < 0) null else major to minor
        }
    } catch (e: ReflectiveOperationException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    override fun read(api: Hal3Api): Boolean {
        require(!api.setter) { "The probe never calls a setter: ${api.methodName}" }
        val manager = telephony ?: throw IllegalStateException("No telephony service")
        val method = TelephonyManager::class.java.getMethod(api.methodName)
        val answer = try {
            method.invoke(manager)
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            throw if (cause is Exception) cause else e
        }
        return answer as? Boolean ?: throw IllegalStateException("The getter did not return a boolean")
    }

    private companion object {
        const val GET_HAL_VERSION: String = "getHalVersion"

        /** The framework constant for the network radio interface service. */
        const val HAL_SERVICE_NETWORK: Int = 4
    }
}
