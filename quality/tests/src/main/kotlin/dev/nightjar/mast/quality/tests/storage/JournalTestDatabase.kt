package dev.nightjar.mast.quality.tests.storage

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import dev.nightjar.mast.store.crypto.SecretSource
import dev.nightjar.mast.store.crypto.SqlCipherOpenHelperFactory
import dev.nightjar.mast.store.crypto.StoreHealthSink
import dev.nightjar.mast.store.db.NightJarDatabase

/**
 * The store database of the storage load test: a real SQLCipher store database under a test file
 * name, with a test key.
 *
 * It never uses `NightJarDatabase.build()`, the app's database name or the Android Keystore. Each
 * [open] after a [close] builds a new Room instance, like the start of a new process.
 */
internal class JournalTestDatabase(private val context: Context, private val name: String) {
    private val key = ByteArray(KEY_BYTES) { (it * 11 + 5).toByte() }
    private val keySource = SecretSource { key.copyOf() }
    private val health = StoreHealthSink { _, _ -> }
    private var current: NightJarDatabase? = null

    /** Opens the database, or returns the open instance. */
    fun open(): NightJarDatabase = current ?: Room.databaseBuilder(context, NightJarDatabase::class.java, name)
        .openHelperFactory(SqlCipherOpenHelperFactory(keySource, health))
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        .build()
        .also { current = it }

    /** Closes the open instance. Does nothing when none is open. */
    fun close() {
        current?.close()
        current = null
    }

    /** Removes only the files of this test database: the main file and its side files. */
    fun removeFiles() {
        close()
        val dir = context.getDatabasePath(name).parentFile ?: return
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith(name) }
            .forEach { it.delete() }
    }

    private companion object {
        const val KEY_BYTES = 32
    }
}
