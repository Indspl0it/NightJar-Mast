package dev.nightjar.mast.store.crypto.salt

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import dev.nightjar.mast.core.api.security.SaltProvider
import dev.nightjar.mast.store.crypto.KekProvider
import dev.nightjar.mast.store.crypto.RecordingHealthSink
import dev.nightjar.mast.store.crypto.StoreKeyException
import dev.nightjar.mast.store.crypto.StoreSecrets
import dev.nightjar.mast.store.crypto.WrappedSecretFile
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A missing salt file is created again only when no salted row exists. The database here has
 * only the two columns that the query reads.
 */
@RunWith(RobolectricTestRunner::class)
class SaltedDataTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val kek = KekProvider { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
    private val health = RecordingHealthSink()
    private lateinit var helper: SupportSQLiteOpenHelper
    private lateinit var db: SupportSQLiteDatabase

    @Before
    fun open() {
        val config = SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
            .name(null)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE events (id INTEGER PRIMARY KEY, type INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE wifi_familiar (bssid_hash TEXT PRIMARY KEY)")
                        db.execSQL("CREATE TABLE sims (id INTEGER PRIMARY KEY, iccid_hash TEXT NOT NULL)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                },
            )
            .build()
        helper = FrameworkSQLiteOpenHelperFactory().create(config)
        db = helper.writableDatabase
    }

    @After
    fun close() {
        helper.close()
    }

    private fun saltFile(databaseExists: Boolean, saltedData: () -> Boolean = { SaltedData.present(db) }) =
        WrappedSecretFile(
            file = File(folder.root, KeystoreSaltProvider.SALT_FILE),
            purpose = KeystoreSaltProvider.SALT_PURPOSE,
            kek = kek,
            existingData = StoreSecrets.saltedDataCheck({ databaseExists }, saltedData),
            health = health,
            secretBytes = SaltProvider.SALT_BYTES,
        )

    @Test
    fun noDatabaseCreatesTheSalt() {
        val salt = saltFile(databaseExists = false, saltedData = { error("must not be asked") }).read()
        assertEquals(SaltProvider.SALT_BYTES, salt.size)
        assertTrue(File(folder.root, KeystoreSaltProvider.SALT_FILE).exists())
    }

    @Test
    fun databaseWithoutSaltedRowsCreatesTheSalt() {
        // A cell observation body (field 1) carries no identifier hash.
        db.execSQL("INSERT INTO events (type) VALUES (1)")
        assertFalse(SaltedData.present(db))

        val salt = saltFile(databaseExists = true).read()
        assertEquals(SaltProvider.SALT_BYTES, salt.size)
    }

    @Test
    fun familiarWifiRowsKeepTheMissingSaltAnError() {
        db.execSQL("INSERT INTO wifi_familiar (bssid_hash) VALUES ('00112233445566778899aabbccddeeff')")
        assertSaltRefused()
    }

    @Test
    fun eventsWithIdentifierHashesKeepTheMissingSaltAnError() {
        for (type in SaltedData.SALTED_EVENT_TYPES) {
            db.execSQL("DELETE FROM events")
            db.execSQL("INSERT INTO events (type) VALUES ($type)")
            assertTrue(SaltedData.present(db), "type $type")
        }
        assertSaltRefused()
    }

    @Test
    fun aCheckThatFailsCountsAsSaltedData() {
        val error = assertFailsWith<StoreKeyException> {
            saltFile(databaseExists = true, saltedData = { throw IllegalStateException("locked") }).read()
        }
        assertEquals(StoreKeyException.Reason.SECRET_MISSING, error.reason)
    }

    @Test
    fun theHashSecretCountsOnlySimRows() {
        // Salted rows do not key the hash secret.
        db.execSQL("INSERT INTO wifi_familiar (bssid_hash) VALUES ('00112233445566778899aabbccddeeff')")
        assertFalse(SaltedData.hashedPresent(db))

        db.execSQL("INSERT INTO sims (iccid_hash) VALUES ('ffeeddccbbaa99887766554433221100')")
        assertTrue(SaltedData.hashedPresent(db))
        // And a SIM row does not key the salt.
        db.execSQL("DELETE FROM wifi_familiar")
        assertFalse(SaltedData.present(db))
    }

    private fun assertSaltRefused() {
        val error = assertFailsWith<StoreKeyException> { saltFile(databaseExists = true).read() }
        assertEquals(StoreKeyException.Reason.SECRET_MISSING, error.reason)
        assertFalse(File(folder.root, KeystoreSaltProvider.SALT_FILE).exists())
    }
}
