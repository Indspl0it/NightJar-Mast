package dev.nightjar.mast.store.crypto

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The plain factory reads no key, opens a plain SQLite file and reports `OPEN` like the SQLCipher one. */
@RunWith(RobolectricTestRunner::class)
class PlainOpenHelperFactoryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val health = RecordingHealthSink()

    @Test
    fun opensAPlainFileAndReportsOpen() {
        val helper = PlainOpenHelperFactory(health).create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name("plain-factory-test.db")
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE t (id INTEGER PRIMARY KEY)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build(),
        )

        val db = helper.writableDatabase
        db.execSQL("INSERT INTO t (id) VALUES (1)")
        db.query("SELECT COUNT(*) FROM t").use {
            assertTrue(it.moveToFirst())
            assertEquals(1, it.getInt(0))
        }
        assertEquals(true, DatabaseModeGuard.isPlainSqlite(context.getDatabasePath("plain-factory-test.db")))
        assertTrue(health.reports.isNotEmpty())
        helper.close()
    }
}
