package dev.nightjar.mast.buildlogic.datasign

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Ed25519 helpers for the data signing tool. Signing and verifying use the JDK. The JDK cannot
 * derive a public key from a private key, so [publicKeyOf] does that with plain curve arithmetic
 * (RFC 8032). That code runs at build time only, on keys the maintainer owns, so it needs no
 * constant-time behaviour.
 */
internal object Ed25519Keys {
    const val SIGNATURE_BYTES: Int = 64
    private const val KEY_BYTES = 32
    private val PKCS8_PREFIX = hex("302e020100300506032b657004220420")
    private val SPKI_PREFIX = hex("302a300506032b6570032100")

    /** A private key as text: PKCS#8 DER in base64, with or without PEM header lines. */
    fun parsePrivateKey(text: String): PrivateKey = KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(pkcs8Of(text)))

    /** The public key of the private key in [text], as base64 SubjectPublicKeyInfo. */
    fun publicKeyOf(text: String): String {
        val pkcs8 = pkcs8Of(text)
        val seed = pkcs8.copyOfRange(PKCS8_PREFIX.size, pkcs8.size)
        return Base64.getEncoder().encodeToString(SPKI_PREFIX + derivePublic(seed))
    }

    fun sign(key: PrivateKey, data: ByteArray): ByteArray = Signature.getInstance("Ed25519").run {
        initSign(key)
        update(data)
        sign()
    }

    fun verify(publicKeyBase64: String, data: ByteArray, signature: ByteArray): Boolean {
        val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64)))
        return Signature.getInstance("Ed25519").run {
            initVerify(key)
            update(data)
            runCatching { verify(signature) }.getOrDefault(false)
        }
    }

    /** A new key as base64 PKCS#8 text. */
    fun generatePrivateKeyText(): String =
        Base64.getEncoder().encodeToString(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().private.encoded)

    private fun pkcs8Of(text: String): ByteArray {
        val body = text.lineSequence().filterNot { it.startsWith("-----") }.joinToString("").filterNot { it.isWhitespace() }
        val der = Base64.getDecoder().decode(body)
        require(der.size == PKCS8_PREFIX.size + KEY_BYTES && der.copyOfRange(0, PKCS8_PREFIX.size).contentEquals(PKCS8_PREFIX)) {
            "The data signing key is not an Ed25519 private key in PKCS#8 form (base64)."
        }
        return der
    }

    private val P = BigInteger.TWO.pow(255) - BigInteger.valueOf(19)
    private val D = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val BASE = Point(
        BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202"),
        BigInteger("46316835694926478169428394003475163141307993866256225615783033603165251855960"),
    )

    private class Point(val x: BigInteger, val y: BigInteger)

    private fun add(a: Point, b: Point): Point {
        val xy = a.x * b.x % P * a.y % P * b.y % P * D % P
        val x = (a.x * b.y + b.x * a.y).mod(P) * (BigInteger.ONE + xy).modInverse(P) % P
        val y = (a.y * b.y + a.x * b.x).mod(P) * (BigInteger.ONE - xy).mod(P).modInverse(P) % P
        return Point(x, y)
    }

    private fun derivePublic(seed: ByteArray): ByteArray {
        val h = MessageDigest.getInstance("SHA-512").digest(seed).copyOfRange(0, KEY_BYTES)
        h[0] = (h[0].toInt() and 248).toByte()
        h[31] = ((h[31].toInt() and 127) or 64).toByte()
        val scalar = BigInteger(1, h.reversedArray())
        var result = Point(BigInteger.ZERO, BigInteger.ONE)
        var addend = BASE
        for (bit in 0 until scalar.bitLength()) {
            if (scalar.testBit(bit)) result = add(result, addend)
            addend = add(addend, addend)
        }
        val encoded = result.y.toByteArray().reversedArray().copyOf(KEY_BYTES)
        // toByteArray is big-endian with a possible sign byte; reversed and cut to 32 bytes it is little-endian.
        if (result.x.testBit(0)) encoded[31] = (encoded[31].toInt() or 0x80).toByte()
        return encoded
    }

    private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
