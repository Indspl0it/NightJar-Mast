package dev.nightjar.mast.app.wiring.carrierapps

import android.Manifest
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionManager
import dev.nightjar.mast.app.wiring.bridge.BridgePackageEnable
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.enforcement.actions.support.PackageChange
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.AppState
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.CarrierAppDevice
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.InstalledApp
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadDevice
import dev.nightjar.mast.enforcement.actions.disable_log_upload.PackageState
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import nightjar.contract.v1.SystemCommand
import java.security.MessageDigest

/**
 * [CarrierAppDevice] on this phone:
 * - subscriptions and carrier configuration from the telephony framework (READ_PHONE_STATE);
 * - installed packages and their signing certificates from the package manager;
 * - the carrier privilege check through the root helper;
 * - package states through `pm` in the root shell ([packages]);
 * - package changes through the bridge ([carrierPackages]) when it is set: a disable names the
 *   carrier-privileged action and carries the SMS role holder. Without it, [packages] changes them.
 *
 * A framework call that throws (for example a missing permission) gives null.
 */
class AndroidCarrierAppDevice(
    private val context: Context,
    private val invoker: RootBinderInvoker,
    private val packages: LogUploadDevice,
    private val io: CoroutineDispatcher,
    private val carrierPackages: BridgePackageEnable? = null,
) : CarrierAppDevice {
    override suspend fun subscriptions(): Map<Int, Int>? = framework {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The SIM slots are not read: the phone state permission is not granted.")
            return@framework null
        }
        val manager = context.getSystemService(SubscriptionManager::class.java) ?: return@framework null
        manager.activeSubscriptionInfoList.orEmpty()
            .filter { it.simSlotIndex in 0..RootBinderRequest.MAX_SLOT }
            .associate { it.simSlotIndex to it.subscriptionId }
    }

    override suspend fun buildFingerprint(): String? = Build.FINGERPRINT.takeIf { it.isNotBlank() }

    override suspend fun installedApps(): List<InstalledApp>? = framework {
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        context.packageManager.getInstalledPackages(flags).map { info ->
            InstalledApp(info.packageName, certificatesOf(info))
        }
    }

    override suspend fun hasCarrierPrivileges(slot: Int, packageName: String): Boolean? {
        val request = try {
            RootBinderRequest.CheckCarrierPrivilege(slot, packageName)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return when (val result = invoker.call(request)) {
            is RootBinderResult.BoolValue -> result.value
            else -> null
        }
    }

    override suspend fun carrierConfigCertificates(slot: Int): Set<String>? = framework {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The carrier certificates are not read: the phone state permission is not granted.")
            return@framework null
        }
        val subId = subscriptionsBlocking()[slot] ?: return@framework null
        val manager = context.getSystemService(CarrierConfigManager::class.java) ?: return@framework null
        // The replacement with a key list needs API 35; the minimum is API 34.
        @Suppress("DEPRECATION")
        val entries = manager.getConfigForSubId(subId)
            ?.getStringArray(CarrierConfigManager.KEY_CARRIER_CERTIFICATE_STRING_ARRAY)
            .orEmpty()
        // Each entry is "<hash>" or "<hash>:<package>,<package>".
        entries.mapNotNull { entry -> entry.substringBefore(':').trim().uppercase().takeIf { HASH.matches(it) } }.toSet()
    }

    override suspend fun appState(packageName: String): AppState? = when (packages.packageState(packageName)) {
        PackageState.ENABLED -> AppState.ENABLED
        PackageState.DISABLED -> AppState.DISABLED
        PackageState.NOT_INSTALLED -> AppState.NOT_INSTALLED
        null -> null
    }

    override suspend fun setAppEnabled(packageName: String, enabled: Boolean): PackageChange {
        val bridge = carrierPackages ?: return packages.setPackageEnabled(packageName, enabled)
        return bridge.setEnabled(packageName, enabled, SystemCommand.PackageEnable.Action.ACTION_DISABLE_CARRIER_PRIVILEGED)
    }

    private fun subscriptionsBlocking(): Map<Int, Int> {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(TAG, "The SIM slots are not read: the phone state permission is not granted.")
            return emptyMap()
        }
        val manager = context.getSystemService(SubscriptionManager::class.java) ?: return emptyMap()
        return manager.activeSubscriptionInfoList.orEmpty().associate { it.simSlotIndex to it.subscriptionId }
    }

    private fun certificatesOf(info: PackageInfo): List<String> {
        val signing = info.signingInfo ?: return emptyList()
        // The current signers first, then older certificates of a key rotation: a carrier rule can
        // name any of them.
        val current = signing.apkContentsSigners.orEmpty().toList()
        val history = if (signing.hasMultipleSigners()) emptyList() else signing.signingCertificateHistory.orEmpty().toList()
        val digest = MessageDigest.getInstance("SHA-256")
        return (current + history).map { cert -> digest.digest(cert.toByteArray()).joinToString("") { "%02X".format(it) } }
            .distinct()
    }

    private suspend fun <T> framework(block: () -> T?): T? = withContext(io) {
        try {
            block()
        } catch (e: SecurityException) {
            NjLog.w(TAG, "A framework read was refused.", e)
            null
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            NjLog.w(TAG, "A framework read failed.", e)
            null
        }
    }

    private companion object {
        const val TAG: String = "AndroidCarrierAppDevice"

        /** A SHA-1 (40) or SHA-256 (64) hash in hexadecimal. */
        val HASH = Regex("[0-9A-F]{40}|[0-9A-F]{64}")
    }
}
