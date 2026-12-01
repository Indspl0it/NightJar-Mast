package dev.nightjar.mast.store.crypto

import android.security.keystore.KeyPermanentlyInvalidatedException
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.store.api.StoreHealth
import dev.nightjar.mast.store.crypto.StoreKeyException.Reason
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.ProviderException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * A random secret stored only in wrapped form.
 *
 * A new secret is [secretBytes] random bytes, encrypted with the key-encryption key (AES-256-GCM,
 * the [purpose] label as associated data) and written to [file]. Later reads unwrap the file.
 * The plaintext secret never touches disk.
 *
 * File format: one version byte, the 12-byte GCM IV, then the ciphertext with its 16-byte tag.
 *
 * A new secret is made only when [existingData] returns false. When data that the secret
 * protects exists, a new secret would orphan that data without notice, so the read fails instead.
 * If [existingData] itself throws, the data is taken to exist.
 *
 * An existing wrapped file is never overwritten or deleted.
 *
 * Failure behaviour. Every failure is reported to [health] and then thrown as [StoreKeyException]:
 * - Keystore failure: [Reason.KEYSTORE_UNAVAILABLE], reported as `RECOVERING`. Nothing is written
 *   or replaced, so a later retry can work. Every Keystore error counts as this, also an
 *   [InvalidKeyException] at cipher start (the Keystore reports a busy state, for example "too
 *   many operations", that way), except the two permanent losses below.
 * - Read or write error: [Reason.IO_ERROR], reported as `RECOVERING`. Nothing is replaced.
 * - File absent with existing data: [Reason.SECRET_MISSING], reported as `CORRUPT`.
 * - File with a bad format or a failed tag, a Keystore key that is permanently invalidated, or a
 *   key-encryption key that is unusable ([KekUnusableException]), with existing data:
 *   [Reason.SECRET_INVALID], reported as `CORRUPT`, and the file is kept. Without existing data
 *   the file is moved aside to `<name>.invalid-<time>` and a new secret is made, because the old
 *   secret is unrecoverable and protects nothing.
 * - A crash during creation leaves either no file or the complete file: the new file is written
 *   to a temporary name, synced, moved into place, and the folder is synced.
 */
class WrappedSecretFile(
    private val file: File,
    private val purpose: String,
    private val kek: KekProvider,
    private val existingData: () -> Boolean,
    private val health: StoreHealthSink,
    private val secretBytes: Int = StoreKeys.SECRET_BYTES,
    private val random: SecureRandom = SecureRandom(),
) : SecretSource {

    init {
        require(secretBytes > 0) { "secretBytes must be positive" }
    }

    private val associatedData: ByteArray = "nightjar-mast/$purpose".encodeToByteArray()

    private val wrappedSize: Int = 1 + IV_BYTES + secretBytes + TAG_BYTES

    // One lock per file path, shared by every instance in the process: two instances for the same
    // file must not both create a secret. Different files have different locks, so a read of one
    // secret never waits for a read of another.
    private val fileLock: Any = lockFor(file)

    /**
     * Reads the secret, or makes it when the rules above allow it.
     *
     * [existingData] is never called while the file lock is held. The check can open the store
     * database, and the database open reads the database key under the open helper lock. A check
     * under the file lock would take the two locks in the opposite order to that open, and the two
     * threads would wait for each other for ever. So a read that needs the answer releases the lock,
     * asks [existingData], and then reads again under the lock with that answer. The second pass
     * looks at the file again, so a secret that another thread made in the meantime is used.
     */
    override fun read(): ByteArray {
        val first = locked { readOrCreate(knownData = null) }
        if (first != null) return first
        val data = dataExists()
        return locked { readOrCreate(knownData = data) }
            ?: throw StoreKeyException(Reason.IO_ERROR, "The $purpose read did not finish")
    }

    private inline fun locked(pass: () -> ByteArray?): ByteArray? = synchronized(fileLock) {
        try {
            pass()
        } catch (e: StoreKeyException) {
            log("store secret $purpose: failed, reason ${e.reason}")
            val state = when (e.reason) {
                Reason.KEYSTORE_UNAVAILABLE, Reason.IO_ERROR -> StoreHealth.State.RECOVERING
                Reason.SECRET_MISSING, Reason.SECRET_INVALID -> StoreHealth.State.CORRUPT
            }
            health.reportSafely(state, e)?.let(e::addSuppressed)
            throw e
        }
    }

    /**
     * One pass under the file lock. Returns null when the pass needs the "existing data" answer and
     * [knownData] is null: the caller then asks [existingData] without the lock and calls again.
     */
    private fun readOrCreate(knownData: Boolean?): ByteArray? {
        if (!file.exists()) {
            val data = knownData ?: return null
            if (data) {
                throw StoreKeyException(
                    Reason.SECRET_MISSING,
                    "The $purpose is missing, and the store holds data keyed with it. Clear the app data to start again.",
                )
            }
            return create().also { log("store secret $purpose: created, file was missing and no data is keyed with it") }
        }
        return try {
            unwrap().also { log("store secret $purpose: unwrapped") }
        } catch (e: StoreKeyException) {
            if (e.reason != Reason.SECRET_INVALID) throw e
            val data = knownData ?: return null
            if (data) throw e
            moveAside()
            create().also { log("store secret $purpose: created, old file was unusable and no data is keyed with it") }
        }
    }

    /** One line per read outcome. The line names the secret, never its bytes. */
    private fun log(line: String) {
        NjLog.i(LOG_TAG, line)
    }

    /** Keeps the unusable file under a new name, so the new secret never overwrites it. */
    private fun moveAside() {
        val dir = file.absoluteFile.parentFile
            ?: throw StoreKeyException(Reason.IO_ERROR, "The wrapped $purpose has no folder")
        val stamp = System.currentTimeMillis()
        val target = (0 until MAX_ASIDE_NAMES)
            .map { n -> File(dir, if (n == 0) "${file.name}$INVALID_SUFFIX$stamp" else "${file.name}$INVALID_SUFFIX$stamp-$n") }
            .firstOrNull { !it.exists() }
            ?: throw StoreKeyException(Reason.IO_ERROR, "No free name to keep the old wrapped $purpose")
        try {
            // No REPLACE_EXISTING: the move fails when a file appeared at the target name. In the
            // same folder the move is a rename.
            Files.move(file.toPath(), target.toPath())
            syncFolder(dir)
        } catch (e: IOException) {
            throw StoreKeyException(Reason.IO_ERROR, "Cannot keep the old wrapped $purpose", e)
        }
    }

    private fun dataExists(): Boolean = try {
        existingData()
    } catch (e: Exception) {
        true
    }

    private fun create(): ByteArray {
        val key = loadKek()
        val secret = ByteArray(secretBytes).also(random::nextBytes)
        try {
            writeAtomically(wrap(key, secret))
        } catch (e: GeneralSecurityException) {
            secret.fill(0)
            if (isPermanentKeyLoss(e)) {
                discardIfInvalidated(e)
                throw StoreKeyException(Reason.SECRET_INVALID, "The Keystore key for the $purpose is invalid", e)
            }
            throw StoreKeyException(Reason.KEYSTORE_UNAVAILABLE, "Cannot wrap the $purpose", e)
        } catch (e: ProviderException) {
            secret.fill(0)
            throw StoreKeyException(Reason.KEYSTORE_UNAVAILABLE, "Cannot wrap the $purpose", e)
        } catch (e: IOException) {
            secret.fill(0)
            throw StoreKeyException(Reason.IO_ERROR, "Cannot write the wrapped $purpose", e)
        }
        return secret
    }

    /**
     * Lets the provider drop a key that the Keystore reports as permanently invalidated. No other
     * error reaches the provider, so no other error can delete a Keystore key.
     */
    private fun discardIfInvalidated(e: GeneralSecurityException) {
        if (e !is KeyPermanentlyInvalidatedException) return
        try {
            kek.discardInvalidated(e)
        } catch (other: RuntimeException) {
            // The invalid key stays. The next unwrap reports it again.
        }
    }

    private fun loadKek(): SecretKey = try {
        kek.kek()
    } catch (e: KekUnusableException) {
        throw StoreKeyException(Reason.SECRET_INVALID, "The Keystore key for the $purpose is unusable", e)
    } catch (e: GeneralSecurityException) {
        throw StoreKeyException(Reason.KEYSTORE_UNAVAILABLE, "The Keystore key is not available", e)
    } catch (e: ProviderException) {
        throw StoreKeyException(Reason.KEYSTORE_UNAVAILABLE, "The Keystore key is not available", e)
    }

    private fun wrap(key: SecretKey, secret: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // No IV is given: the provider makes a random one (the Keystore key requires this).
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(associatedData)
        val sealed = cipher.doFinal(secret)
        val iv = cipher.iv
        if (iv == null || iv.size != IV_BYTES) throw GeneralSecurityException("Unexpected GCM IV size")
        val out = ByteArray(1 + iv.size + sealed.size)
        out[0] = FORMAT_VERSION
        iv.copyInto(out, destinationOffset = 1)
        sealed.copyInto(out, destinationOffset = 1 + iv.size)
        return out
    }

    private fun unwrap(): ByteArray {
        val blob = try {
            file.readBytes()
        } catch (e: IOException) {
            throw StoreKeyException(Reason.IO_ERROR, "Cannot read the wrapped $purpose", e)
        }
        if (blob.size != wrappedSize || blob[0] != FORMAT_VERSION) {
            throw StoreKeyException(Reason.SECRET_INVALID, "The wrapped $purpose has an unknown format")
        }
        val key = loadKek()
        val cipher = try {
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, blob, 1, IV_BYTES))
                updateAAD(associatedData)
            }
        } catch (e: GeneralSecurityException) {
            // Only a permanently invalidated key is a lost secret. Any other error at cipher start,
            // also a plain InvalidKeyException, can be a busy Keystore ("too many operations").
            if (isPermanentKeyLoss(e)) {
                discardIfInvalidated(e)
                throw StoreKeyException(Reason.SECRET_INVALID, "The Keystore key for the $purpose is invalid", e)
            }
            throw StoreKeyException(Reason.KEYSTORE_UNAVAILABLE, "Cannot unwrap the $purpose", e)
        } catch (e: ProviderException) {
            throw StoreKeyException(Reason.KEYSTORE_UNAVAILABLE, "Cannot unwrap the $purpose", e)
        }
        // doFinal always ends the Keystore operation, also when it throws, so no slot stays held.
        return try {
            cipher.doFinal(blob, 1 + IV_BYTES, blob.size - 1 - IV_BYTES)
        } catch (e: AEADBadTagException) {
            throw StoreKeyException(Reason.SECRET_INVALID, "The wrapped $purpose failed authentication", e)
        } catch (e: GeneralSecurityException) {
            throw StoreKeyException(Reason.KEYSTORE_UNAVAILABLE, "Cannot unwrap the $purpose", e)
        } catch (e: ProviderException) {
            throw StoreKeyException(Reason.KEYSTORE_UNAVAILABLE, "Cannot unwrap the $purpose", e)
        }
    }

    private fun writeAtomically(blob: ByteArray) {
        val dir = file.absoluteFile.parentFile ?: throw IOException("No parent directory")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create the directory")
        // A temporary file left by a crash is overwritten here.
        val tmp = File(dir, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(blob)
            out.fd.sync()
        }
        try {
            // A wrapped file is never overwritten. Only this class makes the file, under the
            // process-wide lock of this file path, so the check cannot race inside the process.
            if (file.exists()) throw IOException("The wrapped file exists already")
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
        syncFolder(dir)
    }

    /**
     * Makes the rename durable. Linux and Android open a folder read-only and sync it. Some
     * platforms cannot open a folder at all (Windows hosts that run the unit tests throw
     * [java.nio.file.AccessDeniedException]). There the file system commits the rename itself, so
     * that one case is not an error. Any other failure is a write error.
     */
    private fun syncFolder(dir: File) {
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (e: AccessDeniedException) {
            if (!isWindows) throw e
        }
    }

    internal companion object {
        /** The name part between the file name and the time of an unusable file kept aside. */
        const val INVALID_SUFFIX: String = ".invalid-"
        private const val LOG_TAG = "StoreSecrets"
        private const val MAX_ASIDE_NAMES = 16

        /**
         * True when [error] says the key-encryption key is gone for good: the Keystore reports it
         * as permanently invalidated, or it is unusable. Every other Keystore error can pass.
         */
        fun isPermanentKeyLoss(error: Throwable): Boolean =
            error is KeyPermanentlyInvalidatedException || error is KekUnusableException

        /** The lock of each wrapped file, by absolute normalized path. Entries are a few objects. */
        private val FILE_LOCKS = ConcurrentHashMap<String, Any>()

        /** The process-wide lock of [file]. No disk access. */
        fun lockFor(file: File): Any = FILE_LOCKS.computeIfAbsent(file.absoluteFile.normalize().path) { Any() }

        val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val FORMAT_VERSION: Byte = 1
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
    }
}
