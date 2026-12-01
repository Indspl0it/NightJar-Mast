package dev.nightjar.mast.store.export.bundle

import dev.nightjar.mast.store.export.redact.OwnIdentifiers
import java.io.IOException
import java.io.InputStream

/**
 * The facts about this phone and app that the manifest records. A value that is not known is
 * null, and the manifest writes null for it; nothing is guessed.
 *
 * @property appVersion the app version name.
 * @property deviceModel the phone model, for example from `Build.MODEL`.
 * @property buildFingerprint the Android build fingerprint.
 * @property modemBuild the modem build (`EXT_BUILD_ID`), or null when not read.
 * @property tier the data-source tier name, for example `T1`, or null before the first probe.
 * @property profileId the matched device profile, or null when none matched.
 * @property profileVersion the version of that profile, or null.
 */
data class ExportDeviceInfo(
    val appVersion: String,
    val deviceModel: String?,
    val buildFingerprint: String?,
    val modemBuild: String?,
    val tier: String?,
    val profileId: String?,
    val profileVersion: Long?,
)

/** What the bundle needs from outside the store. The app binds it. */
interface ExportContextSource {
    /** The device facts for the manifest. */
    suspend fun deviceInfo(): ExportDeviceInfo

    /**
     * The identifiers of this device that the default redaction removes: the IMSI, IMEI, ICCID and
     * phone number of every SIM, as read now. [OwnIdentifiers.NONE] when they cannot be read; the
     * manifest then states that the own identifiers were unknown.
     */
    suspend fun ownIdentifiers(): OwnIdentifiers
}

/**
 * One file for `raw/` of the bundle, chosen on the export sheet.
 *
 * @property path the path in the bundle. It must be under `raw/`, with no empty, `.` or `..` part.
 * @property ts the time of the data in the file, in UTC epoch milliseconds.
 * @property identifiersRemoved true when [open] gives a QMDL capture with the identifier frames (SIM
 *   card and SIM manager) removed. The default redaction keeps only such files.
 * @property open opens the file for reading. The caller closes the stream. It is called two times:
 *   once for the hash and once for the copy, and the two reads must give the same bytes.
 */
class RawFileSource(
    val path: String,
    val ts: Long,
    val identifiersRemoved: Boolean = false,
    private val open: () -> InputStream,
) {
    /** Opens the file. */
    @Throws(IOException::class)
    fun openStream(): InputStream = open()
}
