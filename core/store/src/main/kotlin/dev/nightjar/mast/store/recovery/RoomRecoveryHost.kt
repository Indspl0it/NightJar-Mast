package dev.nightjar.mast.store.recovery

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.crypto.SecretSource
import dev.nightjar.mast.store.crypto.SqlCipherLibrary
import dev.nightjar.mast.store.crypto.StoreKeys
import dev.nightjar.mast.store.crypto.rawKeyLiteral
import dev.nightjar.mast.store.db.NightJarDatabase
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File

/**
 * The [RecoveryHost] over the app database.
 *
 * The database is one Room instance for the life of the process, and its open helper cannot open
 * again after a close (it zeroes the key). So:
 * - When the database is not open (the open failed because the file is corrupt), [close] returns
 *   true and [open] opens the same Room instance again. Room then makes the schema-v1 tables in
 *   the new empty file, with the same key.
 * - When the database is open (the corruption showed during a read or a write), [close] returns
 *   false. Recovery then runs at the next start, before the database is used.
 */
class RoomRecoveryHost(
    private val db: NightJarDatabase,
    context: Context,
) : RecoveryHost {

    override val databaseFile: File = context.getDatabasePath(StoreKeys.DATABASE_NAME)

    override suspend fun close(): Boolean = !db.isOpen

    override suspend fun open(): SupportSQLiteDatabase = db.openHelper.writableDatabase

    override suspend fun refresh() {
        db.invalidationTracker.refreshVersionsAsync()
    }
}

/**
 * Opens a corrupt database file with SQLCipher, read-only, with the store key.
 *
 * - [key] is the store's own database key ([dev.nightjar.mast.store.crypto.StoreSecrets.databaseKey]),
 *   so the salvage reuses the key that the store unwrapped and starts no second Keystore
 *   operation. When the key cannot be read, the open fails and nothing is salvaged.
 * - The error handler does nothing, so SQLCipher never deletes the file when it finds corruption.
 * - The key literal is zeroed when the connection is closed.
 */
class SqlCipherSalvageOpener(private val key: SecretSource) : SalvageOpener {

    override fun <T> read(file: File, block: (SupportSQLiteDatabase) -> T): T {
        SqlCipherLibrary.ensureLoaded()
        val secret = key.read()
        val literal = try {
            rawKeyLiteral(secret)
        } finally {
            secret.fill(0)
        }
        try {
            val keepFile = DatabaseErrorHandler { _, _ -> }
            val db = SQLiteDatabase.openDatabase(
                file.absolutePath,
                literal,
                null,
                SQLiteDatabase.OPEN_READONLY,
                keepFile,
                null,
            )
            return db.use(block)
        } finally {
            literal.fill(0)
        }
    }
}
