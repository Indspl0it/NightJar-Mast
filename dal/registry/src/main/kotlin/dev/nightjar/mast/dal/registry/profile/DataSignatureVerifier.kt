package dev.nightjar.mast.dal.registry.profile

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.ProviderException
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Checks the detached signature of one bundled data file. */
fun interface DataSignatureVerifier {
    /** True only when [signature] is a valid signature of [data]. Never throws. */
    fun verify(data: ByteArray, signature: ByteArray): Boolean
}

/**
 * Checks Ed25519 signatures with the data signing public key that the build puts in the APK.
 *
 * The build writes one `<file>.sig` (the raw 64-byte signature) next to each data file and the
 * public key, as base64 SubjectPublicKeyInfo, to [PUBLIC_KEY_ASSET].
 */
class Ed25519DataVerifier private constructor(private val key: PublicKey) : DataSignatureVerifier {

    override fun verify(data: ByteArray, signature: ByteArray): Boolean {
        if (signature.size != SIGNATURE_BYTES) return false
        return try {
            Signature.getInstance(ALGORITHM).run {
                initVerify(key)
                update(data)
                verify(signature)
            }
        } catch (e: GeneralSecurityException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        } catch (e: ProviderException) {
            false
        }
    }

    companion object {
        /** The asset path of the public key. */
        const val PUBLIC_KEY_ASSET: String = "security/data-signing.pub"

        /** The suffix of the signature file next to each data file. */
        const val SIGNATURE_SUFFIX: String = ".sig"

        /** The size of an Ed25519 signature. */
        const val SIGNATURE_BYTES: Int = 64

        /** The largest public key file this class reads, in bytes. */
        const val MAX_KEY_FILE_BYTES: Int = 1024

        private const val ALGORITHM = "Ed25519"
        private const val SPKI_BYTES = 44
        private val SPKI_PREFIX = byteArrayOf(
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
        )

        /**
         * Makes a verifier from the text of the public key file: base64 of an Ed25519
         * SubjectPublicKeyInfo, with or without white space. Returns null when the text is not
         * such a key or this runtime has no Ed25519.
         */
        fun fromPublicKeyText(text: String): Ed25519DataVerifier? {
            if (text.length > MAX_KEY_FILE_BYTES) return null
            val der = try {
                Base64.getDecoder().decode(text.filterNot { it.isWhitespace() })
            } catch (e: IllegalArgumentException) {
                return null
            }
            if (der.size != SPKI_BYTES || !der.copyOfRange(0, SPKI_PREFIX.size).contentEquals(SPKI_PREFIX)) return null
            return try {
                Ed25519DataVerifier(KeyFactory.getInstance(ALGORITHM).generatePublic(X509EncodedKeySpec(der)))
            } catch (e: GeneralSecurityException) {
                null
            } catch (e: ProviderException) {
                null
            }
        }
    }
}
