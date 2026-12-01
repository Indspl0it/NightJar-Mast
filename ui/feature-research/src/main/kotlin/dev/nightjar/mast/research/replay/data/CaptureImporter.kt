package dev.nightjar.mast.research.replay.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.inject.Inject
import javax.inject.Singleton

/** Encrypts a file stream at rest. */
interface StreamCipher {
    /** Wraps [out] so that everything written to it is encrypted. Closing the result closes [out]. */
    fun encrypting(out: OutputStream): OutputStream

    /**
     * Wraps [input], a stream that [encrypting] wrote, so that reading it gives the plain bytes.
     * Reading to the end checks the authentication tag, and a changed file fails with an
     * [java.io.IOException].
     */
    fun decrypting(input: java.io.InputStream): java.io.InputStream =
        throw UnsupportedOperationException("This cipher cannot decrypt.")
}

/**
 * AES-GCM with a key in the Android Keystore. The file starts with the 12-byte IV. The key never
 * leaves the Keystore.
 */
internal class KeystoreStreamCipher @Inject constructor() : StreamCipher {
    override fun encrypting(out: OutputStream): OutputStream {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        out.write(cipher.iv)
        return CipherOutputStream(out, cipher)
    }

    override fun decrypting(input: java.io.InputStream): java.io.InputStream {
        val iv = ByteArray(IV_BYTES)
        var filled = 0
        while (filled < iv.size) {
            val read = input.read(iv, filled, iv.size - filled)
            if (read < 0) throw java.io.IOException("The file has no IV.")
            filled += read
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), javax.crypto.spec.GCMParameterSpec(TAG_BITS, iv))
        return javax.crypto.CipherInputStream(input, cipher)
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "nightjar_replay_captures"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/** The result of an import. */
sealed interface CaptureImport {
    data class Imported(val capture: ImportedCapture) : CaptureImport

    /** The file is not QMDL, PCAP or PCAPNG. */
    data object UnknownFormat : CaptureImport

    /** The file is larger than [CaptureImporter.MAX_BYTES]. */
    data object TooLarge : CaptureImport

    data object ReadFailed : CaptureImport
}

/**
 * One stored copy in the import folder.
 *
 * @property id The importer ID of the copy.
 * @property bytes The size of the original file, or the size on this phone when the side file is missing.
 * @property savedAtMs When it was imported, or the file time when the side file is missing.
 * @property capture The copy as a Replay source, or null when its side file is missing or not valid.
 */
data class StoredImport(
    val id: String,
    val bytes: Long,
    val savedAtMs: Long,
    val capture: ImportedCapture?,
)

/**
 * Copies a capture file into app storage, encrypted, and hashes the original bytes. A failed or
 * refused import leaves no file behind. A small side file next to each copy keeps the list facts
 * (name, format, size, hash, time), so the import list survives a restart.
 */
@Singleton
class CaptureImporter internal constructor(
    private val directory: () -> File,
    private val cipher: StreamCipher,
    private val nowMs: () -> Long,
    private val resolver: ((Uri) -> Pair<String, InputStream>?)? = null,
) {
    @Inject
    internal constructor(@ApplicationContext context: Context, cipher: StreamCipher) :
        this({ File(context.noBackupFilesDir, DIRECTORY) }, cipher, System::currentTimeMillis, resolverFor(context))

    /** Imports the file at [uri] from the Storage Access Framework. */
    fun import(uri: Uri): CaptureImport {
        val opened = resolver?.invoke(uri) ?: return CaptureImport.ReadFailed
        return opened.second.use { import(opened.first, it) }
    }

    /** Imports [input] named [displayName]. The caller closes [input]. */
    fun import(displayName: String, input: InputStream): CaptureImport {
        val head = ByteArray(HEAD_BYTES)
        val headRead = try {
            readFully(input, head)
        } catch (_: IOException) {
            return CaptureImport.ReadFailed
        }
        val format = CaptureFormat.detect(displayName, head.copyOf(headRead)) ?: return CaptureImport.UnknownFormat
        val dir = directory()
        if (!dir.isDirectory && !dir.mkdirs()) return CaptureImport.ReadFailed
        val id = UUID.randomUUID().toString()
        val target = File(dir, "$id$SUFFIX")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val outcome: CaptureImport? = try {
            cipher.encrypting(target.outputStream()).use { out ->
                out.write(head, 0, headRead)
                digest.update(head, 0, headRead)
                total = headRead.toLong()
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_BYTES) return@use CaptureImport.TooLarge
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
                null
            }
        } catch (_: IOException) {
            CaptureImport.ReadFailed
        } catch (_: java.security.GeneralSecurityException) {
            CaptureImport.ReadFailed
        }
        if (outcome != null) {
            target.delete()
            return outcome
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        val capture = ImportedCapture(id, displayName.take(MAX_NAME), format, total, hash, nowMs())
        // The list facts survive a restart in a side file. Without it the stored copy still lists (see stored()).
        writeMeta(dir, capture)
        return CaptureImport.Imported(capture)
    }

    /**
     * The stored copies in the import folder, newest first, at most [MAX_LISTED]. It reads the folder
     * and the small side files only, never a copy itself, so the list survives a restart of the app and
     * costs little. Call it off the main thread. A missing folder gives an empty list.
     *
     * A copy has its list facts from its side file. A copy without a valid side file (imported by an
     * older build, or the side file write failed) still lists, so the user can see and delete it: it
     * has no [StoredImport.capture], because its name and format are not known and NightJar does not guess.
     */
    fun stored(): List<StoredImport> {
        val dir = directory()
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(SUFFIX) } ?: return emptyList()
        return files
            .filter { ID_PATTERN.matches(it.name.removeSuffix(SUFFIX)) }
            .sortedByDescending { it.lastModified() }
            .take(MAX_LISTED)
            .map { file ->
                val id = file.name.removeSuffix(SUFFIX)
                val capture = readMeta(dir, id)
                StoredImport(
                    id = id,
                    bytes = capture?.bytes ?: file.length().coerceAtLeast(0L),
                    savedAtMs = capture?.importedAtMs ?: file.lastModified().coerceAtLeast(0L),
                    capture = capture,
                )
            }
            .sortedWith(compareByDescending<StoredImport> { it.savedAtMs }.thenBy { it.id })
    }

    private fun writeMeta(dir: File, capture: ImportedCapture) {
        val meta = File(dir, "${capture.id}$META_SUFFIX")
        val temp = File(dir, "${capture.id}$META_SUFFIX.tmp")
        val properties = Properties().apply {
            setProperty(KEY_NAME, capture.displayName)
            setProperty(KEY_FORMAT, capture.format.name)
            setProperty(KEY_BYTES, capture.bytes.toString())
            setProperty(KEY_SHA256, capture.sha256)
            setProperty(KEY_AT, capture.importedAtMs.toString())
        }
        try {
            temp.outputStream().use { properties.store(it, null) }
            if (!temp.renameTo(meta)) temp.delete()
        } catch (_: IOException) {
            temp.delete()
        }
    }

    private fun readMeta(dir: File, id: String): ImportedCapture? {
        val meta = File(dir, "$id$META_SUFFIX")
        if (!meta.isFile || meta.length() > MAX_META_BYTES) return null
        val properties = try {
            Properties().apply { meta.inputStream().use { load(it) } }
        } catch (_: IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val name = properties.getProperty(KEY_NAME)?.take(MAX_NAME)?.takeIf { it.isNotBlank() } ?: return null
        val format = CaptureFormat.entries.firstOrNull { it.name == properties.getProperty(KEY_FORMAT) } ?: return null
        val bytes = properties.getProperty(KEY_BYTES)?.toLongOrNull()?.takeIf { it >= 0L } ?: return null
        val sha256 = properties.getProperty(KEY_SHA256).orEmpty().takeIf { SHA_PATTERN.matches(it) }.orEmpty()
        val at = properties.getProperty(KEY_AT)?.toLongOrNull()?.takeIf { it >= 0L } ?: return null
        return ImportedCapture(id, name, format, bytes, sha256, at)
    }

    /**
     * Opens the stored copy of [capture] as plain bytes, or null when the file is gone or the id is
     * not one that this importer made. The caller closes the stream. Reading it to the end checks
     * the file: a changed file fails with an [IOException].
     */
    fun open(capture: ImportedCapture): InputStream? {
        if (!ID_PATTERN.matches(capture.id)) return null
        val file = File(directory(), "${capture.id}$SUFFIX")
        if (!file.isFile) return null
        return try {
            cipher.decrypting(file.inputStream())
        } catch (_: IOException) {
            null
        } catch (_: java.security.GeneralSecurityException) {
            null
        }
    }

    /**
     * Deletes the stored copy of the capture with [id]. False when the id is not one that this
     * importer made, or the file is gone or cannot be deleted.
     */
    fun delete(id: String): Boolean {
        if (!ID_PATTERN.matches(id)) return false
        val dir = directory()
        val file = File(dir, "$id$SUFFIX")
        val gone = file.isFile && file.delete()
        // The side file goes with the copy. A side file without a copy never lists.
        val meta = File(dir, "$id$META_SUFFIX")
        if (meta.exists()) meta.delete()
        return gone
    }

    private fun readFully(input: InputStream, into: ByteArray): Int {
        var filled = 0
        while (filled < into.size) {
            val read = input.read(into, filled, into.size - filled)
            if (read < 0) break
            filled += read
        }
        return filled
    }

    companion object {
        /** Opens a Storage Access Framework URI and reads its display name. */
        private fun resolverFor(context: Context): (Uri) -> Pair<String, InputStream>? = { uri ->
            val name = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull() ?: uri.lastPathSegment ?: "capture"
            runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()?.let { name to it }
        }

        /** 512 MiB. */
        const val MAX_BYTES: Long = 512L * 1024 * 1024
        const val DIRECTORY: String = "replay_captures"
        private const val SUFFIX = ".enc"
        private const val META_SUFFIX = ".meta"
        private val ID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val SHA_PATTERN = Regex("[0-9a-f]{64}")

        /** The most stored copies that [stored] lists; the newest files win. */
        const val MAX_LISTED: Int = 500
        private const val MAX_META_BYTES = 4L * 1024
        private const val KEY_NAME = "name"
        private const val KEY_FORMAT = "format"
        private const val KEY_BYTES = "bytes"
        private const val KEY_SHA256 = "sha256"
        private const val KEY_AT = "imported_at_ms"
        private const val HEAD_BYTES = 16
        private const val BUFFER_BYTES = 64 * 1024
        private const val MAX_NAME = 120
    }
}
