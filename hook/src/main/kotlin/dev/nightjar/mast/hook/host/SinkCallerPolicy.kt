package dev.nightjar.mast.hook.host

/**
 * Decides which processes may call the app's hook sink.
 *
 * A caller is accepted only when both rules hold:
 * - One package that runs with the calling UID is a known hook peer ([PEER_PACKAGES]): the
 *   system server (`android`, UID 1000), the phone process (UID 1001), the LPA packages and
 *   the Qualcomm RIL tunnel (shared UID `android.uid.qtiphone`).
 * - That package is signed with the platform certificate: its certificate digests equal those
 *   of the package `android`. The LPA packages ([SYSTEM_SIGNED_PEERS]) are Google packages,
 *   not signed with the platform certificate on a GMS phone. For
 *   them a system package passes too: Android keeps the signature of a preinstalled package on
 *   every update, so an app from outside cannot take that package name.
 *
 * Unknown facts never pass: no package list, no certificate, or an empty set means reject.
 * The platform certificate does not change while the app runs, so the first known value is kept.
 */
internal class SinkCallerPolicy(private val identity: PeerIdentity) {
    @Volatile
    private var platformDigests: Set<String>? = null

    /** The peer package that [uid] runs, when [uid] is an accepted caller. Null otherwise. */
    fun acceptedPeer(uid: Int): String? {
        if (uid < 0) return null
        val platform = platform() ?: return null
        val packages = safe { identity.packagesForUid(uid) } ?: return null
        return packages
            .filter { it in PEER_PACKAGES }
            .sorted()
            .firstOrNull { pkg -> platformSigned(pkg, platform) || systemSignedPeer(pkg) }
    }

    private fun platformSigned(pkg: String, platform: Set<String>): Boolean {
        val digests = safe { identity.certDigests(pkg) }
        return !digests.isNullOrEmpty() && digests == platform
    }

    private fun systemSignedPeer(pkg: String): Boolean =
        pkg in SYSTEM_SIGNED_PEERS && safe { identity.isSystemPackage(pkg) } == true

    /** True when [uid] is an accepted caller. */
    fun isAllowed(uid: Int): Boolean = acceptedPeer(uid) != null

    private fun platform(): Set<String>? {
        platformDigests?.let { return it }
        val read = safe { identity.certDigests(PLATFORM_PACKAGE) }?.takeIf { it.isNotEmpty() } ?: return null
        platformDigests = read
        return read
    }

    private inline fun <T> safe(read: () -> T?): T? = try {
        read()
    } catch (_: Exception) {
        null
    }

    companion object {
        /** The package whose certificate is the platform certificate. */
        const val PLATFORM_PACKAGE: String = "android"

        /** Packages of the processes that LSPosed loads the hooks into. */
        val PEER_PACKAGES: Set<String> = setOf(
            PLATFORM_PACKAGE,
            "com.android.phone",
            "com.android.euicc",
            "com.google.android.euicc",
            "com.qualcomm.qcrilmsgtunnel",
        )

        /** Peers that a system package also satisfies, without the platform certificate. */
        val SYSTEM_SIGNED_PEERS: Set<String> = setOf(
            "com.android.euicc",
            "com.google.android.euicc",
        )
    }
}
