package dev.nightjar.mast.hook.plugins.aosp.lpa

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Process
import de.robv.android.xposed.XposedBridge
import dev.nightjar.mast.hook.payload.ipc.HostContext
import java.lang.reflect.Member
import java.lang.reflect.Method

/** [EsimHost] inside the phone process. */
internal class AndroidEsimHost : EsimHost {
    override fun hasConsent(bundle: Any?): Boolean = try {
        (bundle as? Bundle)?.getBoolean(EXTRA_RESOLUTION_CONSENT, false) == true
    } catch (_: RuntimeException) {
        // A bundle that does not unparcel holds no readable consent.
        false
    }

    /**
     * True when an LPA package has foreground importance (an LPA screen is in front), false when
     * it has a lower importance or is not running, null when neither source answers.
     * - First source: ActivityManager.getPackageImportance, a system API that needs
     *   PACKAGE_USAGE_STATS. The phone app declares that permission and is platform signed, so the
     *   phone process gets it.
     * - Fallback: the running processes. The phone app does not declare REAL_GET_TASKS, so on
     *   stock builds this list holds only its own processes, and the answer is then unknown.
     */
    override fun lpaInForeground(): Boolean? {
        val manager = try {
            HostContext.find()?.getSystemService(ActivityManager::class.java)
        } catch (_: RuntimeException) {
            null
        } ?: return null
        return byPackageImportance(manager) ?: byProcessList(manager)
    }

    /** The answer from getPackageImportance, or null when the call is missing or refused. */
    private fun byPackageImportance(manager: ActivityManager): Boolean? {
        val method = packageImportance ?: return null
        val importances = EsimConfirm.LPA_PACKAGES.map { name ->
            try {
                method.invoke(manager, name) as? Int
            } catch (_: ReflectiveOperationException) {
                null
            } catch (_: RuntimeException) {
                null
            }
        }
        if (importances.all { it == null }) return null
        return importances.any { it != null && it <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND }
    }

    private fun byProcessList(manager: ActivityManager): Boolean? = try {
        val processes = manager.runningAppProcesses
        when {
            processes == null -> null
            processes.none { it.uid != Process.myUid() } -> null
            else -> processes.any { process ->
                val lpa = process.processName in EsimConfirm.LPA_PACKAGES ||
                    process.pkgList.orEmpty().any { it in EsimConfirm.LPA_PACKAGES }
                lpa && process.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            }
        }
    } catch (_: RuntimeException) {
        null
    }

    override fun callerToken(): Long? = try {
        val token = Binder.clearCallingIdentity()
        Binder.restoreCallingIdentity(token)
        token
    } catch (_: RuntimeException) {
        null
    }

    override fun runAsCaller(token: Long?, block: () -> Unit): Boolean {
        token ?: return false
        val previous = try {
            Binder.clearCallingIdentity()
        } catch (_: RuntimeException) {
            return false
        }
        return try {
            Binder.restoreCallingIdentity(token)
            block()
            true
        } catch (_: Exception) {
            false
        } finally {
            Binder.restoreCallingIdentity(previous)
        }
    }

    override fun invokeOriginal(method: Member, thisObject: Any?, args: Array<Any?>) {
        XposedBridge.invokeOriginalMethod(method, thisObject, args)
    }

    override fun sendError(callback: Any?): Boolean {
        val intent = callback as? PendingIntent ?: return false
        val context = HostContext.find() ?: return false
        return try {
            intent.send(context, RESULT_ERROR, Intent())
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private companion object {
        /** ActivityManager.getPackageImportance(String), a system API not in the public SDK. */
        val packageImportance: Method? = try {
            ActivityManager::class.java.getMethod("getPackageImportance", String::class.java)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        }

        /** EuiccService.EXTRA_RESOLUTION_CONSENT. */
        const val EXTRA_RESOLUTION_CONSENT = "android.service.euicc.extra.RESOLUTION_CONSENT"

        /** EuiccManager.EMBEDDED_SUBSCRIPTION_RESULT_ERROR. */
        const val RESULT_ERROR = 2
    }
}
