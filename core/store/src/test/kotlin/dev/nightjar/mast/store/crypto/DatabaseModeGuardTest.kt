package dev.nightjar.mast.store.crypto

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatabaseModeGuardTest {

    private val folder: File = kotlin.io.path.createTempDirectory("mode-guard").toFile()
    private val database = File(folder, "nightjar.db")

    private val plainBytes = "SQLite format 3\u0000".toByteArray(Charsets.ISO_8859_1) + ByteArray(100) { 7 }
    private val cipherBytes = ByteArray(200) { (it * 31 + 5).toByte() }

    private fun guard(encrypted: Boolean) = DatabaseModeGuard(database, encrypted) { 1234L }

    private fun write(bytes: ByteArray) {
        database.writeBytes(bytes)
        File(folder, "nightjar.db-wal").writeBytes(byteArrayOf(1))
        File(folder, "nightjar.db-shm").writeBytes(byteArrayOf(2))
    }

    @Test
    fun aMissingOrShortFileIsLeftAlone() {
        assertEquals(DatabaseModeGuard.Result.NONE, guard(true).run())
        database.writeBytes(ByteArray(5))
        assertEquals(DatabaseModeGuard.Result.NONE, guard(false).run())
        assertTrue(database.isFile)
    }

    @Test
    fun aFileOfTheWantedModeStaysInPlace() {
        write(plainBytes)
        assertEquals(DatabaseModeGuard.Result.NONE, guard(false).run())
        assertTrue(database.isFile)

        write(cipherBytes)
        assertEquals(DatabaseModeGuard.Result.NONE, guard(true).run())
        assertTrue(database.isFile)
    }

    @Test
    fun aPlainFileMovesAsideWhenTheBuildWantsEncryption() {
        write(plainBytes)

        assertEquals(DatabaseModeGuard.Result.MOVED, guard(true).run())

        assertFalse(database.exists())
        assertFalse(File(folder, "nightjar.db-wal").exists())
        assertTrue(File(folder, "nightjar.db.plain-aside-1234").isFile)
        assertTrue(File(folder, "nightjar.db.plain-aside-1234-wal").isFile)
        assertTrue(File(folder, "nightjar.db.plain-aside-1234-shm").isFile)
        assertTrue(File(folder, "nightjar.db.plain-aside-1234").readBytes().contentEquals(plainBytes))
    }

    @Test
    fun anEncryptedFileMovesAsideWhenTheBuildWantsAPlainFileAndIsNeverDeleted() {
        write(cipherBytes)

        assertEquals(DatabaseModeGuard.Result.MOVED, guard(false).run())

        assertFalse(database.exists())
        assertTrue(File(folder, "nightjar.db.encrypted-aside-1234").readBytes().contentEquals(cipherBytes))
    }
}
