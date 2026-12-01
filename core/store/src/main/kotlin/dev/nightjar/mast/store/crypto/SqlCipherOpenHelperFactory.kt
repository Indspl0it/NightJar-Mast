package dev.nightjar.mast.store.crypto

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import dev.nightjar.mast.store.api.StoreHealth
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/**
 * Opens the database with SQLCipher 4 and the raw database key.
 *
 * - [create] only records the configuration. It reads no key and loads no library, so Room can
 *   build the database object on any thread, also the main thread, without a Keystore operation
 *   or a disk read. The key is read at the first open, which Room runs on its query thread.
 * - A key that cannot be read fails that open with [StoreKeyUnavailableException]. The next open
 *   tries again (the key source limits how often it asks the Keystore).
 * - The key from [keySource] goes to SQLCipher as a raw-key literal, so no PBKDF2 runs. The
 *   factory zeroes its own copy of the key as soon as the literal exists.
 * - SQLCipher keeps the literal while the helper is open, because the connection pool keys each
 *   new connection with it. The helper zeroes the literal when it is closed. Do not use a helper
 *   again after [SupportSQLiteOpenHelper.close].
 * - Write-ahead logging is always on. A request to turn it off is ignored.
 * - Each connection gets `foreign_keys=ON`, `secure_delete=ON` and `cipher_memory_security=OFF`
 *   before Room sees it.
 * - Key failures surface from the first open as [StoreKeyUnavailableException], with the
 *   [StoreKeyException] as cause. The key source decides whether a new key may be made (see
 *   [WrappedSecretFile]) and reports the failure to the health sink.
 * - A database that SQLCipher reports as corrupt is never deleted. A wrong key also shows as
 *   "file is not a database", and deleting the file then would lose all data. The factory
 *   reports `CORRUPT` to [health] and the open fails.
 * - Each successful open reports `OPEN` to [health].
 */
class SqlCipherOpenHelperFactory(
    private val keySource: SecretSource,
    private val health: StoreHealthSink,
) : SupportSQLiteOpenHelper.Factory {

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        KeyedOpenHelper(configuration, health) { keyed ->
            val key = try {
                keySource.read()
            } catch (e: StoreKeyException) {
                throw StoreKeyUnavailableException(e)
            }
            val literal = try {
                rawKeyLiteral(key)
            } finally {
                key.fill(0)
            }
            try {
                SqlCipherLibrary.ensureLoaded()
                SupportOpenHelperFactory(literal, null, true).create(keyed) to literal
            } catch (e: Throwable) {
                literal.fill(0)
                throw e
            }
        }
}

/**
 * The database key cannot be read now, so the database cannot open. [keyError] (also the cause)
 * says why. The message never contains key material. A later open tries again.
 */
class StoreKeyUnavailableException(val keyError: StoreKeyException) :
    IllegalStateException("The database key is not available", keyError)

/** Loads the SQLCipher native library once per process. */
internal object SqlCipherLibrary {
    private val loaded: Unit by lazy { System.loadLibrary("sqlcipher") }

    fun ensureLoaded() = loaded
}

/** Applies the per-connection settings, then hands each step to Room's callback. */
internal class ConfigureCallback(
    private val delegate: SupportSQLiteOpenHelper.Callback,
    private val health: StoreHealthSink,
) : SupportSQLiteOpenHelper.Callback(delegate.version) {

    override fun onConfigure(db: SupportSQLiteDatabase) {
        applyConnectionSettings(db)
        delegate.onConfigure(db)
    }

    override fun onCreate(db: SupportSQLiteDatabase) = delegate.onCreate(db)

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onUpgrade(db, oldVersion, newVersion)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onDowngrade(db, oldVersion, newVersion)

    override fun onOpen(db: SupportSQLiteDatabase) {
        delegate.onOpen(db)
        health.reportSafely(StoreHealth.State.OPEN, null)
    }

    /** Reports and keeps the files. The base class and Room's callback would delete them. */
    override fun onCorruption(db: SupportSQLiteDatabase) {
        health.reportSafely(StoreHealth.State.CORRUPT, DatabaseCorruptException(db.path))
    }

    companion object {
        /**
         * `cipher_memory_security` is process-wide. `foreign_keys` and `secure_delete` belong to
         * the connection. All writes run on the primary connection, which this callback configures.
         */
        fun applyConnectionSettings(db: SupportSQLiteDatabase) {
            db.query("PRAGMA cipher_memory_security = OFF").use { it.moveToFirst() }
            db.query("PRAGMA secure_delete = ON").use { it.moveToFirst() }
            db.setForeignKeyConstraintsEnabled(true)
        }
    }
}

/** SQLCipher reported the database at [path] as corrupt or keyed with another key. */
class DatabaseCorruptException(val path: String?) : Exception("The database is corrupt or has another key")

/**
 * Makes the SQLCipher helper at the first open, forces write-ahead logging and zeroes the key
 * literal on close. After close, opening a database throws [IllegalStateException]: the zeroed
 * literal would otherwise reach SQLCipher as a wrong key.
 *
 * [makeDelegate] gets the keyed configuration and returns the SQLCipher helper with the key
 * literal that it uses. When it throws, nothing is kept and the next open calls it again. Its
 * key failures are already reported by the key source, so they are rethrown without a report.
 *
 * An open of the made helper that fails is reported to [health] and rethrown: `CORRUPT` when
 * SQLCipher says the file is not a database or is corrupt (some versions throw this without
 * calling `onCorruption`), otherwise `RECOVERING` (for example a full disk), because a retry can
 * work.
 */
internal class KeyedOpenHelper(
    private val configuration: SupportSQLiteOpenHelper.Configuration,
    private val health: StoreHealthSink,
    private val makeDelegate: (SupportSQLiteOpenHelper.Configuration) -> Pair<SupportSQLiteOpenHelper, ByteArray>,
) : SupportSQLiteOpenHelper {

    private val lock = Any()

    // Guarded by lock.
    private var delegate: SupportSQLiteOpenHelper? = null
    private var keyLiteral: ByteArray? = null

    @Volatile
    private var closed = false

    override val databaseName: String?
        get() = configuration.name

    /** Write-ahead logging is always on. A request to turn it off is ignored. */
    override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit

    override val writableDatabase: SupportSQLiteDatabase
        get() {
            val helper = delegate()
            return reportingFailure { helper.writableDatabase }
        }

    override val readableDatabase: SupportSQLiteDatabase
        get() {
            val helper = delegate()
            return reportingFailure { helper.readableDatabase }
        }

    private fun delegate(): SupportSQLiteOpenHelper = synchronized(lock) {
        check(!closed) { "The open helper is closed" }
        delegate ?: makeAndKeep()
    }

    // Called with lock held.
    private fun makeAndKeep(): SupportSQLiteOpenHelper {
        val keyed = SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
            .name(configuration.name)
            .callback(ConfigureCallback(configuration.callback, health))
            .noBackupDirectory(configuration.useNoBackupDirectory)
            .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
            .build()
        val (made, literal) = makeDelegate(keyed)
        try {
            made.setWriteAheadLoggingEnabled(true)
        } catch (e: RuntimeException) {
            literal.fill(0)
            throw e
        }
        delegate = made
        keyLiteral = literal
        return made
    }

    private inline fun reportingFailure(open: () -> SupportSQLiteDatabase): SupportSQLiteDatabase = try {
        open()
    } catch (e: RuntimeException) {
        val state = if (isCorruption(e)) StoreHealth.State.CORRUPT else StoreHealth.State.RECOVERING
        health.reportSafely(state, e)?.let(e::addSuppressed)
        throw e
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            try {
                delegate?.close()
            } finally {
                keyLiteral?.fill(0)
                delegate = null
                keyLiteral = null
            }
        }
    }
}

/** True when [error] or one of its causes says the file is not a database or is corrupt. */
internal fun isCorruption(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(MAX_CAUSES).any { cause ->
        val message = cause.message.orEmpty()
        cause.javaClass.simpleName.contains("Corrupt") ||
            cause.javaClass.simpleName.contains("NotADatabase") ||
            message.contains("file is not a database", ignoreCase = true) ||
            message.contains("database disk image is malformed", ignoreCase = true)
    }

private const val MAX_CAUSES = 16
