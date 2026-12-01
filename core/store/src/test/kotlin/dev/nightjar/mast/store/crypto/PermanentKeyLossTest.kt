package dev.nightjar.mast.store.crypto

import android.security.keystore.KeyPermanentlyInvalidatedException
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.InvalidKeyException
import java.security.UnrecoverableKeyException
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Android Keystore exception classes need the Robolectric runtime. */
@RunWith(RobolectricTestRunner::class)
class PermanentKeyLossTest {

    @Test
    fun aPermanentlyInvalidatedKeyIsAPermanentLoss() {
        assertTrue(WrappedSecretFile.isPermanentKeyLoss(KeyPermanentlyInvalidatedException()))
    }

    @Test
    fun otherKeystoreErrorsAreNotAPermanentLoss() {
        // A busy Keystore ("too many operations") and a Keystore restart arrive as these types.
        assertFalse(WrappedSecretFile.isPermanentKeyLoss(InvalidKeyException("Keystore operation failed")))
        assertFalse(WrappedSecretFile.isPermanentKeyLoss(UnrecoverableKeyException("Failed to obtain information about key")))
    }
}
