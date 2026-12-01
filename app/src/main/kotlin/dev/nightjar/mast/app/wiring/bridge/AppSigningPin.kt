package dev.nightjar.mast.app.wiring.bridge

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Process
import java.security.MessageDigest

/** Reads the app values that the bridge checks on connect. */
internal object AppSigningPin {
    private const val UNKNOWN_VERSION = "unknown"

    /**
     * The version name, the UID and the SHA-256 of the signing certificate of this app.
     *
     * The pin is null when the app has more than one signer or no signer: the bridge compares one
     * certificate, so a guess would fail the connection or, worse, pin the wrong key.
     */
    fun identity(context: Context): AppIdentity {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
        )
        val signing = info.signingInfo
        val signers: Array<out Signature> = when {
            signing == null -> emptyArray()
            signing.hasMultipleSigners() -> emptyArray()
            else -> signing.apkContentsSigners.orEmpty()
        }
        val pin = signers.singleOrNull()?.let { sha256(it.toByteArray()) }
        return AppIdentity(
            appVersion = info.versionName ?: UNKNOWN_VERSION,
            appUid = Process.myUid(),
            certPin = pin,
        )
    }

    /** SHA-256 of [bytes]. */
    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
