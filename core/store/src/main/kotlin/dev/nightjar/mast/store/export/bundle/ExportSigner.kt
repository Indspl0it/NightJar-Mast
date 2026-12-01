package dev.nightjar.mast.store.export.bundle

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.nightjar.mast.store.crypto.StoreKeys
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/** The export key could not be made, read or used. The bundle is not written. */
class ExportSigningException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Signs the export manifest with an EC P-256 key. */
interface ExportSigner {
    /** The public key as DER `SubjectPublicKeyInfo` (EC P-256). */
    @Throws(ExportSigningException::class)
    fun publicKeySpki(): ByteArray

    /** The ECDSA-SHA256 signature of [message], DER encoded. */
    @Throws(ExportSigningException::class)
    fun sign(message: ByteArray): ByteArray
}

/** The checks that every signer applies to its key. */
internal object ExportKeyRules {
    private const val P256_BITS = 256

    /** True when [key] is an EC key on a 256-bit curve. */
    fun isP256(key: PublicKey): Boolean = key is ECPublicKey && key.params.curve.field.fieldSize == P256_BITS

    /** The DER signature of [message] with [privateKey]. */
    fun sign(privateKey: PrivateKey, message: ByteArray): ByteArray {
        val signature = Signature.getInstance(SIGNATURE_ALGORITHM)
        signature.initSign(privateKey)
        signature.update(message)
        return signature.sign()
    }

    const val SIGNATURE_ALGORITHM: String = "SHA256withECDSA"
}

/**
 * The export key in the Android Keystore under alias [alias].
 *
 * The key is made on first use: EC P-256, for signing with SHA-256 only. The private key never
 * leaves the Keystore. It needs no user authentication, so an export works with the app lock off.
 * The fresh authentication for an export with identifiers is checked before the bundle is written.
 * A key under the alias that is not EC P-256 is an error, never replaced in silence.
 */
class AndroidKeystoreExportSigner(private val alias: String = ALIAS) : ExportSigner {
    private val lock = Any()

    override fun publicKeySpki(): ByteArray = guarded { entry().certificate.publicKey.encoded }

    override fun sign(message: ByteArray): ByteArray = guarded { ExportKeyRules.sign(entry().privateKey, message) }

    private fun entry(): KeyStore.PrivateKeyEntry = synchronized(lock) {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = store.getEntry(alias, null)
        val entry = when (existing) {
            null -> {
                generate()
                store.getEntry(alias, null) as? KeyStore.PrivateKeyEntry
                    ?: throw ExportSigningException("The export key was made but cannot be read")
            }
            is KeyStore.PrivateKeyEntry -> existing
            else -> throw ExportSigningException("The export key alias holds a key of another kind")
        }
        if (!ExportKeyRules.isP256(entry.certificate.publicKey)) {
            throw ExportSigningException("The export key is not an EC P-256 key")
        }
        entry
    }

    private fun generate() {
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
        generator.initialize(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec(CURVE))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build(),
        )
        generator.generateKeyPair()
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: ExportSigningException) {
        throw e
    } catch (e: GeneralSecurityException) {
        throw ExportSigningException("The export key cannot be used: ${e.javaClass.simpleName}", e)
    } catch (e: java.io.IOException) {
        throw ExportSigningException("The Keystore cannot be read", e)
    } catch (e: RuntimeException) {
        // Keystore providers throw ProviderException and IllegalStateException on some devices.
        throw ExportSigningException("The export key cannot be used: ${e.javaClass.simpleName}", e)
    }

    companion object {
        /** The Keystore alias of the export key. */
        const val ALIAS: String = StoreKeys.EXPORT_SIGN_ALIAS

        private const val KEYSTORE = "AndroidKeyStore"
        private const val CURVE = "secp256r1"
    }
}
