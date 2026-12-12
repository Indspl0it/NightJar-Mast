package dev.nightjar.mast.app.wiring.bridge

import android.os.Build
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.profile.AssetRead
import dev.nightjar.mast.dal.registry.profile.DeviceIdentity
import dev.nightjar.mast.dal.registry.profile.DeviceProfileLoader
import dev.nightjar.mast.dal.registry.profile.DeviceProfileParser
import dev.nightjar.mast.dal.registry.profile.LoadedProfile
import dev.nightjar.mast.dal.registry.profile.ProfileAssetSource
import dev.nightjar.mast.dal.registry.profile.ProfileMatcher
import dev.nightjar.mast.dal.registry.profile.QdbEntry
import dev.nightjar.mast.dal.registry.profile.QdbRole
import nightjar.contract.v1.QdbDigest
import okio.ByteString.Companion.toByteString

/**
 * The bundled device profile that the bridge gets in `Configure`, as the exact file bytes.
 *
 * @property bytes the profile file, unchanged.
 * @property mainQdbSha256 SHA-256 of the main message database (32 bytes).
 * @property qdbs one digest for each message database of the profile.
 */
class BundledProfile(
    val bytes: ByteArray,
    val mainQdbSha256: ByteArray,
    val qdbs: List<QdbDigest>,
) {
    /** Shows sizes only. */
    override fun toString(): String = "BundledProfile(bytes=${bytes.size}, qdbs=${qdbs.size})"

    companion object {
        private const val GUID_BYTES = 16
        private const val SHA256_BYTES = 32

        /**
         * The profile from its file bytes and database list. Null when the file or the list is
         * empty or an entry is not valid hex of the right length. The main database is the entry
         * with the main role, or the first entry when no entry has a role.
         */
        fun of(bytes: ByteArray, entries: List<QdbEntry>): BundledProfile? {
            if (bytes.isEmpty() || entries.isEmpty()) return null
            val digests = entries.map { entry ->
                val guid = Hex.decode(entry.guid, GUID_BYTES) ?: return null
                val sha = Hex.decode(entry.sha256, SHA256_BYTES) ?: return null
                QdbDigest(guid = guid.toByteString(), sha256 = sha.toByteString())
            }
            val main = entries.firstOrNull { it.role == QdbRole.MAIN } ?: entries.first()
            val mainSha = Hex.decode(main.sha256, SHA256_BYTES) ?: return null
            return BundledProfile(bytes.copyOf(), mainSha, digests)
        }
    }
}

/** Gives the bundled profile of this phone. */
fun interface BundledProfileSource {
    /** The profile, or null when no bundled profile matches this phone. Never throws. */
    fun current(): BundledProfile?
}

/**
 * The bundled profile that matches this phone.
 *
 * It scans the bundled profiles with the same checks as the profile registry (schema and linter),
 * picks the automatic match for the running phone and reads the exact bytes of that file. A profile
 * that the user imports in research mode is never sent to the bridge. The scan runs once; the
 * result depends only on the APK assets.
 *
 * @param source the bundled data files.
 * @param identity the running phone.
 * @param loader the profile scan.
 */
class AssetBundledProfileSource(
    private val source: ProfileAssetSource,
    private val identity: () -> DeviceIdentity = ::runningDevice,
    private val loader: DeviceProfileLoader = DeviceProfileLoader(source, ProfileLinter()),
) : BundledProfileSource {
    private val lock = Any()
    private var loaded = false
    private var cached: BundledProfile? = null

    override fun current(): BundledProfile? = synchronized(lock) {
        if (!loaded) {
            cached = try {
                read()
            } catch (e: RuntimeException) {
                null
            }
            loaded = true
        }
        cached
    }

    private fun read(): BundledProfile? {
        val match: LoadedProfile = ProfileMatcher.match(identity(), loader.load().accepted) ?: return null
        val bytes = (source.read(match.file, DeviceProfileParser.MAX_PROFILE_BYTES) as? AssetRead.Bytes)?.bytes
            ?: return null
        return BundledProfile.of(bytes, match.profile.qdb.qdbs)
    }
}

/** The identity of the running phone for the profile match. */
internal fun runningDevice(): DeviceIdentity =
    DeviceIdentity(manufacturer = Build.MANUFACTURER, model = Build.MODEL, fingerprint = Build.FINGERPRINT)

/** Lower-case or upper-case hex text to bytes. */
internal object Hex {
    /** The bytes of [text], or null when it is not hex or does not give exactly [size] bytes. */
    fun decode(text: String, size: Int): ByteArray? {
        if (text.length != size * 2) return null
        val out = ByteArray(size)
        for (i in 0 until size) {
            val high = Character.digit(text[i * 2], HEX_RADIX)
            val low = Character.digit(text[i * 2 + 1], HEX_RADIX)
            if (high < 0 || low < 0) return null
            out[i] = ((high shl NIBBLE_BITS) or low).toByte()
        }
        return out
    }

    private const val HEX_RADIX = 16
    private const val NIBBLE_BITS = 4
}
