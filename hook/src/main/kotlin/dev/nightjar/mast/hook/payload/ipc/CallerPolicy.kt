package dev.nightjar.mast.hook.payload.ipc

/**
 * Package facts the caller check needs. The Android implementation asks the PackageManager of the
 * hooked process. Every method returns null when the fact is unknown, and never throws.
 */
internal interface PackageIdentity {
    /** UID of the installed NightJar app, or null when it is not installed or not visible. */
    fun appUid(): Int?

    /** SHA-256 digests (lower-case hex) of the installed app's current signing certificates. */
    fun appCertDigests(): Set<String>?

    /** SHA-256 digests of the signing certificates of the module APK that this code came from. */
    fun moduleCertDigests(): Set<String>?
}

/**
 * Decides which binder peers the hook process trusts. A peer is trusted only when every fact is
 * known: an unknown UID or an unknown certificate is never trusted.
 *
 * The module certificates do not change while the process runs, so the first known value is kept.
 * The app's UID and certificates are read again on every check, so a reinstall takes effect.
 */
internal class CallerPolicy(private val identity: PackageIdentity) {
    @Volatile
    private var moduleDigests: Set<String>? = null

    /**
     * The UID of the app, vouched for by the system server through the relay (see [SinkRelayRules]).
     * A hooked process may not see the app at all (package visibility, a hiding module), so its own
     * package lookup cannot give the UID. The system server always sees the app and has checked its
     * signature, so its word is enough. Null when no relay vouched.
     */
    @Volatile
    private var vouchedUid: Int? = null

    /** Records the app UID that the system server vouched for. */
    fun vouch(appUid: Int) {
        vouchedUid = appUid
    }

    /** Forgets the vouched UID: the relayed link ended. */
    fun clearVouch() {
        vouchedUid = null
    }

    /** True when the installed NightJar app is signed with the same certificates as the module APK. */
    fun isTrustedApp(): Boolean {
        if (vouchedUid != null) return true
        val module = moduleDigests() ?: return false
        val app = safe { identity.appCertDigests() } ?: return false
        return app.isNotEmpty() && app == module
    }

    /** True when [callingUid] is the NightJar app's UID and the app is trusted. */
    fun isAllowedCaller(callingUid: Int): Boolean {
        val appUid = safe { identity.appUid() } ?: vouchedUid ?: return false
        return appUid == callingUid && isTrustedApp()
    }

    private fun moduleDigests(): Set<String>? {
        moduleDigests?.let { return it }
        val read = safe { identity.moduleCertDigests() }?.takeIf { it.isNotEmpty() } ?: return null
        moduleDigests = read
        return read
    }

    private inline fun <T> safe(read: () -> T?): T? = try {
        read()
    } catch (_: Throwable) {
        null
    }
}
