package dev.nightjar.mast.store.crypto

import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

/**
 * Opens the database as a plain SQLite file, for a debug build ([DatabaseEncryption] off).
 *
 * It keeps the rules of [SqlCipherOpenHelperFactory] that do not depend on the key: write-ahead
 * logging, the connection settings, the `OPEN` and `CORRUPT` reports to [health], and a corrupt file
 * is never deleted. It reads no key and loads no native library.
 */
class PlainOpenHelperFactory(private val health: StoreHealthSink) : SupportSQLiteOpenHelper.Factory {

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        KeyedOpenHelper(configuration, health) { configured ->
            FrameworkSQLiteOpenHelperFactory().create(configured) to ByteArray(0)
        }
}
