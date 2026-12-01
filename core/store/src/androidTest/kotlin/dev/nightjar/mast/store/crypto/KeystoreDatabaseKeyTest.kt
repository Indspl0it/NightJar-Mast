package dev.nightjar.mast.store.crypto

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.store.api.StoreHealth
import org.junit.After
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Runs on a device or emulator. Uses the test app's own Keystore and files, never the NightJar
 * app's. The hardware check needs a real phone, because emulators keep keys in software.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreDatabaseKeyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val keyFile = File(context.noBackupFilesDir, StoreKeys.DATABASE_KEY_FILE)
    private val dbName = "crypto-keystore-test.db"

    @After
    fun removeTestState() {
        context.deleteDatabase(dbName)
        context.deleteDatabase(StoreKeys.DATABASE_NAME)
        keyFile.delete()
        File(context.noBackupFilesDir, StoreKeys.HASH_SECRET_FILE).delete()
        val keyStore = KeyStore.getInstance(AndroidKeystoreKek.ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(StoreKeys.KEK_ALIAS)) keyStore.deleteEntry(StoreKeys.KEK_ALIAS)
    }

    private fun keyInfo(key: SecretKey): KeyInfo =
        SecretKeyFactory.getInstance(key.algorithm, AndroidKeystoreKek.ANDROID_KEYSTORE)
            .getKeySpec(key, KeyInfo::class.java) as KeyInfo

    @Test
    fun kekIsAes256GcmInTheKeystoreAndNotBoundToUserAuthentication() {
        val key = AndroidKeystoreKek(context).kek()
        val keyStore = KeyStore.getInstance(AndroidKeystoreKek.ANDROID_KEYSTORE).apply { load(null) }
        assertTrue(keyStore.containsAlias("nj_db_kek"))

        val info = keyInfo(key)
        assertEquals(KeyProperties.KEY_ALGORITHM_AES, key.algorithm)
        assertEquals(256, info.keySize)
        assertTrue(KeyProperties.BLOCK_MODE_GCM in info.blockModes)
        assertFalse(info.isUserAuthenticationRequired)
    }

    @Test
    fun kekIsInStrongBoxWhenPresentOtherwiseInTheTee() {
        assumeFalse("Emulators keep keys in software", isEmulator())
        val info = keyInfo(AndroidKeystoreKek(context).kek())
        val hasStrongBox = context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        if (hasStrongBox) {
            assertTrue(
                info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX ||
                    info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
            )
        } else {
            assertEquals(KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT, info.securityLevel)
        }
    }

    private val health = RecordingHealthSink()

    /** The production wiring for the database key, with the test database as the protected data. */
    private fun wrappedKey(): WrappedSecretFile = WrappedSecretFile(
        keyFile,
        StoreKeys.DATABASE_KEY_PURPOSE,
        AndroidKeystoreKek(context),
        existingData = { context.getDatabasePath(dbName).exists() },
        health = health,
    )

    private fun configuration(): SupportSQLiteOpenHelper.Configuration =
        SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) = db.execSQL("CREATE TABLE t (id INTEGER)")
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

    private fun productionFactory(): SqlCipherOpenHelperFactory = SqlCipherOpenHelperFactory(wrappedKey(), health)

    @Test
    fun theSameKekIsLoadedAgain() {
        val secret = wrappedKey().read()
        // A new provider loads the existing alias and unwraps the same key.
        assertContentEquals(secret, wrappedKey().read())
    }

    @Test
    fun freshInstallOpenStoresOnlyTheWrappedKeyInNoBackupFiles() {
        assertFalse(keyFile.exists())
        val captured = mutableListOf<ByteArray>()
        val wrapped = wrappedKey()
        val factory = SqlCipherOpenHelperFactory({ wrapped.read().also { captured += it.copyOf() } }, health)
        factory.create(configuration()).use { it.writableDatabase }

        assertTrue(keyFile.exists(), "Wrapped key expected at noBackupFilesDir/db.key.enc")
        assertEquals(File(context.noBackupFilesDir, "db.key.enc"), keyFile)
        val key = captured.single()
        assertEquals(32, key.size)
        assertFalse(key.all { it == 0.toByte() })
        assertFalse(keyFile.readBytes().containsRun(key), "The plaintext key must not be on disk")
        assertFalse(context.getDatabasePath(dbName).readBytes().containsRun(key))
        assertFalse(File(context.noBackupFilesDir, StoreKeys.DATABASE_KEY_FILE + ".tmp").exists())
        assertEquals(listOf(StoreHealth.State.OPEN), health.states())
    }

    @Test
    fun laterRunReusesTheWrappedKeyAndKeepsTheData() {
        productionFactory().create(configuration()).use { it.writableDatabase.execSQL("INSERT INTO t (id) VALUES (7)") }
        val wrappedBefore = keyFile.readBytes()

        productionFactory().create(configuration()).use { helper ->
            helper.writableDatabase.query("SELECT id FROM t").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(7, cursor.getInt(0))
            }
        }
        assertContentEquals(wrappedBefore, keyFile.readBytes())
    }

    @Test
    fun existingDatabaseWithMissingKeyFileFailsKeepsTheDatabaseAndReportsCorrupt() {
        productionFactory().create(configuration()).use { it.writableDatabase }
        val database = context.getDatabasePath(dbName)
        val length = database.length()
        assertTrue(keyFile.delete())
        health.reports.clear()

        val helper = productionFactory().create(configuration())
        val error = assertFailsWith<StoreKeyUnavailableException> { helper.writableDatabase }.keyError
        assertEquals(StoreKeyException.Reason.SECRET_MISSING, error.reason)
        assertFalse(keyFile.exists(), "No new key may be made for an existing database")
        assertEquals(length, database.length())
        assertEquals(listOf(StoreHealth.State.CORRUPT), health.states())
    }

    @Test
    fun existingDatabaseWithLostKeystoreKeyFailsKeepsBothFilesAndReportsCorrupt() {
        productionFactory().create(configuration()).use { it.writableDatabase }
        val wrappedBefore = keyFile.readBytes()
        val keyStore = KeyStore.getInstance(AndroidKeystoreKek.ANDROID_KEYSTORE).apply { load(null) }
        keyStore.deleteEntry(StoreKeys.KEK_ALIAS)
        health.reports.clear()

        val helper = productionFactory().create(configuration())
        val error = assertFailsWith<StoreKeyUnavailableException> { helper.writableDatabase }.keyError
        assertEquals(StoreKeyException.Reason.SECRET_INVALID, error.reason)
        assertContentEquals(wrappedBefore, keyFile.readBytes())
        assertTrue(context.getDatabasePath(dbName).exists())
        assertEquals(listOf(StoreHealth.State.CORRUPT), health.states())
    }

    @Test
    fun keyFileWithoutDatabaseIsReused() {
        // A crash after the key was written but before the database was created.
        val first = wrappedKey().read()
        val captured = mutableListOf<ByteArray>()
        val wrapped = wrappedKey()
        SqlCipherOpenHelperFactory({ wrapped.read().also { captured += it.copyOf() } }, health)
            .create(configuration()).use { it.writableDatabase }
        assertContentEquals(first, captured.single())
    }

    @Test
    fun moduleSecretsRefuseToRecreateWhileTheStoreDatabaseExists() {
        val storeDatabase = context.getDatabasePath(StoreKeys.DATABASE_NAME)
        storeDatabase.parentFile?.mkdirs()
        storeDatabase.writeBytes(ByteArray(16))
        assertTrue(StoreCryptoModule.databaseExists(context))
        val hashSecret = StoreCryptoModule.wrappedSecret(
            context,
            StoreKeys.HASH_SECRET_FILE,
            StoreKeys.HASH_SECRET_PURPOSE,
            AndroidKeystoreKek(context),
            health,
        )

        val error = assertFailsWith<StoreKeyException> { hashSecret.read() }
        assertEquals(StoreKeyException.Reason.SECRET_MISSING, error.reason)
        assertFalse(File(context.noBackupFilesDir, StoreKeys.HASH_SECRET_FILE).exists())
    }

    private fun isEmulator(): Boolean =
        Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish") ||
            Build.FINGERPRINT.contains("generic")
}

/** True when [run] occurs as a contiguous run inside this array. */
private fun ByteArray.containsRun(run: ByteArray): Boolean {
    if (run.isEmpty() || run.size > size) return false
    return (0..size - run.size).any { start -> run.indices.all { this[start + it] == run[it] } }
}
