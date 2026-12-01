package dev.nightjar.mast.store.crypto

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenFailureClassificationTest {

    private class SQLiteDatabaseCorruptException(message: String) : RuntimeException(message)
    private class SQLiteNotADatabaseException(message: String) : RuntimeException(message)

    @Test
    fun notADatabaseMessageIsCorruption() {
        assertTrue(isCorruption(RuntimeException("file is not a database (code 26)")))
        assertTrue(isCorruption(RuntimeException("File Is Not A Database")))
    }

    @Test
    fun malformedImageIsCorruption() {
        assertTrue(isCorruption(RuntimeException("database disk image is malformed (code 11)")))
    }

    @Test
    fun corruptionExceptionTypesAreCorruptionEvenWithoutMessage() {
        assertTrue(isCorruption(SQLiteDatabaseCorruptException("")))
        assertTrue(isCorruption(SQLiteNotADatabaseException("")))
    }

    @Test
    fun aWrappedCauseIsFound() {
        assertTrue(isCorruption(IllegalStateException("open failed", RuntimeException("file is not a database"))))
    }

    @Test
    fun otherFailuresAreNotCorruption() {
        assertFalse(isCorruption(RuntimeException("database or disk is full (code 13)")))
        assertFalse(isCorruption(RuntimeException()))
        assertFalse(isCorruption(IllegalStateException("unable to open database file")))
    }

    @Test
    fun aCauseCycleEnds() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertFalse(isCorruption(a))
    }
}
