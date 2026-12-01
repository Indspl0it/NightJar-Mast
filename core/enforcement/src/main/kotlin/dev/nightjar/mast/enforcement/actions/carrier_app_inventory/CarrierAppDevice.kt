package dev.nightjar.mast.enforcement.actions.carrier_app_inventory

import dev.nightjar.mast.enforcement.actions.support.PackageChange

/** The state of one package for user 0. */
enum class AppState {
    ENABLED,
    DISABLED,

    /** The package is not on this phone. */
    NOT_INSTALLED,
}

/**
 * One installed package.
 *
 * @property packageName The package name.
 * @property certSha256 The SHA-256 hashes of its signing certificates, upper-case hexadecimal.
 *   Empty when they cannot be read.
 */
data class InstalledApp(val packageName: String, val certSha256: List<String>)

/**
 * The phone calls of the carrier app inventory. The app binds it:
 * - the installed packages and their certificates from the package manager;
 * - the carrier privilege check of one package on one SIM through the root helper
 *   (`checkCarrierPrivilegesForPackage`);
 * - the certificate list of the carrier configuration of each SIM;
 * - `pm` through the root shell to read, disable and enable a package.
 *
 * Without a binding the action is not supported. Every call answers quickly and never throws for a
 * refused or failed call: it returns null or false.
 */
interface CarrierAppDevice {
    /**
     * The active subscription of each SIM slot (slot to subscription ID), or null when it cannot be
     * read. An empty map means no SIM.
     */
    suspend fun subscriptions(): Map<Int, Int>?

    /** The build fingerprint, so that an OTA is seen. Null when it cannot be read. */
    suspend fun buildFingerprint(): String?

    /** Every installed package of user 0, or null when the list cannot be read. */
    suspend fun installedApps(): List<InstalledApp>?

    /** True when [packageName] has carrier privileges on the SIM in [slot]; null when unknown. */
    suspend fun hasCarrierPrivileges(slot: Int, packageName: String): Boolean?

    /**
     * The certificate hashes (upper-case hexadecimal, SHA-1 or SHA-256) that the carrier
     * configuration of the SIM in [slot] grants carrier privileges to, or null when unknown.
     */
    suspend fun carrierConfigCertificates(slot: Int): Set<String>?

    /** The state of [packageName], or null when it cannot be read. */
    suspend fun appState(packageName: String): AppState?

    /**
     * Enables or disables [packageName] for user 0. The answer says if the call succeeded and if the
     * old state was not saved.
     */
    suspend fun setAppEnabled(packageName: String, enabled: Boolean): PackageChange
}
