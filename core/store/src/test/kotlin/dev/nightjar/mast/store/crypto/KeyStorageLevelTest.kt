package dev.nightjar.mast.store.crypto

import android.security.keystore.KeyProperties
import dev.nightjar.mast.core.api.security.NjLog
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.security.KeyStoreException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The security level of the database key, read from a fake [KeyInfoSource]. */
class KeyStorageLevelTest {
    private val lines = mutableListOf<String>()
    private val previous = NjLog.sink

    @Before
    fun capture() {
        NjLog.sink = NjLog.Sink { _, _, message -> lines += message }
    }

    @After
    fun restore() {
        NjLog.sink = previous
    }

    private fun reader(level: Int?) = DatabaseKeyStorageLevelReader(KeyInfoSource { level })

    @Test
    fun eachSecurityLevelMapsToItsStorageLevel() {
        assertEquals(KeyStorageLevel.STRONGBOX, reader(KeyProperties.SECURITY_LEVEL_STRONGBOX).read())
        assertEquals(KeyStorageLevel.TEE, reader(KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT).read())
        assertEquals(KeyStorageLevel.SOFTWARE, reader(KeyProperties.SECURITY_LEVEL_SOFTWARE).read())
        assertEquals(KeyStorageLevel.UNKNOWN, reader(KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE).read())
        assertEquals(KeyStorageLevel.UNKNOWN, reader(KeyProperties.SECURITY_LEVEL_UNKNOWN).read())
    }

    @Test
    fun onlyASoftwareKeyIsInSoftware() {
        assertTrue(KeyStorageLevel.SOFTWARE.inSoftware)
        assertFalse(KeyStorageLevel.TEE.inSoftware)
        assertFalse(KeyStorageLevel.STRONGBOX.inSoftware)
        // An unknown level is not reported as software: the line would claim what is not known.
        assertFalse(KeyStorageLevel.UNKNOWN.inSoftware)
    }

    @Test
    fun noKeyGivesUnknown() {
        assertEquals(KeyStorageLevel.UNKNOWN, reader(null).read())
    }

    @Test
    fun aKeystoreErrorGivesUnknownAndALogLineWithTheTypeOnly() {
        val failing = DatabaseKeyStorageLevelReader(KeyInfoSource { throw KeyStoreException("secret detail") })

        assertEquals(KeyStorageLevel.UNKNOWN, failing.read())
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("KeyStoreException"))
        assertFalse(lines.single().contains("secret"))
    }

    @Test
    fun aGoodReadWritesOneLogLineWithTheLevel() {
        reader(KeyProperties.SECURITY_LEVEL_SOFTWARE).read()

        assertEquals(listOf("The database key is kept in: SOFTWARE."), lines)
    }
}
