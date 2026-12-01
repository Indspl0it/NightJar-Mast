package dev.nightjar.mast.store.crypto

import android.security.keystore.KeyPermanentlyInvalidatedException
import dev.nightjar.mast.store.api.StoreHealth
import java.security.GeneralSecurityException
import javax.crypto.SecretKey

/** Names and sizes of the store secrets. Changing any value makes existing installs unreadable. */
object StoreKeys {
    /** Android Keystore alias of the AES-256-GCM key that wraps every store secret. */
    const val KEK_ALIAS: String = "nj_db_kek"

    /** Wrapped database key, in `noBackupFilesDir`. */
    const val DATABASE_KEY_FILE: String = "db.key.enc"

    /** Wrapped per-install secret for identifier hashes, in `noBackupFilesDir`. */
    const val HASH_SECRET_FILE: String = "hash.key.enc"

    /** Wrapped file key for encrypted app files, in `noBackupFilesDir`. */
    const val FILE_KEY_FILE: String = "files.key.enc"

    /**
     * File name of the store database in the app database folder. The database module must use
     * this name: every store secret refuses to replace itself while this file exists.
     */
    const val DATABASE_NAME: String = "nightjar.db"

    /** Size of every store secret: 256 bits. */
    const val SECRET_BYTES: Int = 32

    /** Purpose labels, bound into each wrapped file so one file cannot stand in for another. */
    const val DATABASE_KEY_PURPOSE: String = "database-key"
    const val HASH_SECRET_PURPOSE: String = "identifier-hash-secret"
    const val FILE_KEY_PURPOSE: String = "file-key"

    /** Android Keystore alias of the export signing key. It must match the export signer. */
    const val EXPORT_SIGN_ALIAS: String = "nj_export_sign"

    /** Android Keystore alias of the replay capture key. It must match the capture importer. */
    const val REPLAY_CAPTURE_ALIAS: String = "nightjar_replay_captures"

    /**
     * Every Android Keystore alias that NightJar makes. A wipe deletes these names and no other:
     * the Keystore can hold other keys (for example passkeys), and NightJar never lists or clears it.
     */
    val APP_KEYSTORE_ALIASES: List<String> = listOf(KEK_ALIAS, EXPORT_SIGN_ALIAS, REPLAY_CAPTURE_ALIAS)
}

/** Supplies the key-encryption key. The production source is the Android Keystore. */
fun interface KekProvider {
    /** Returns the AES key that wraps and unwraps store secrets. */
    @Throws(GeneralSecurityException::class)
    fun kek(): SecretKey

    /**
     * The Keystore reported the key as permanently invalidated ([cause]). The provider may drop
     * it, so that a new key can be made when no data needs the old one. This is the only case in
     * which the key may be deleted. The default does nothing. It must not throw.
     */
    fun discardInvalidated(cause: KeyPermanentlyInvalidatedException) = Unit
}

/**
 * Supplies a secret in plaintext. Each call returns a new array that the caller owns and must
 * zero with `fill(0)` after use.
 */
fun interface SecretSource {
    @Throws(StoreKeyException::class)
    fun read(): ByteArray
}

/**
 * Receives health changes found by the crypto layer: `OPEN` after the database opens,
 * `RECOVERING` after a failure that a retry can fix, `CORRUPT` after a failure that needs the
 * user (lost key, corrupt database). The database module binds the implementation that backs
 * [StoreHealth]. A report must not block and must not throw.
 */
fun interface StoreHealthSink {
    fun report(state: StoreHealth.State, cause: Throwable?)
}

/**
 * Reports and never throws: a failing sink must not hide the store failure or break an open.
 * Returns the sink's own failure, or null.
 */
internal fun StoreHealthSink.reportSafely(state: StoreHealth.State, cause: Throwable?): Throwable? = try {
    report(state, cause)
    null
} catch (e: Exception) {
    e
}

/** A store secret cannot be created, read or unwrapped. The message never contains key material. */
class StoreKeyException(
    val reason: Reason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {

    enum class Reason {
        /** The Keystore failed or is busy. Nothing was changed. A later retry can work. */
        KEYSTORE_UNAVAILABLE,

        /** The wrapped secret file is absent while data that it protects exists. */
        SECRET_MISSING,

        /**
         * The wrapped secret file has a bad format or fails authentication, or the Keystore key
         * was lost or invalidated. The secret cannot be recovered. The file is kept.
         */
        SECRET_INVALID,

        /** The wrapped secret file cannot be read or written. Nothing was replaced. */
        IO_ERROR,
    }
}
