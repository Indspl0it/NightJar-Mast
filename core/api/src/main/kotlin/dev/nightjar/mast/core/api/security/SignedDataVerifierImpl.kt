package dev.nightjar.mast.core.api.security

import dev.nightjar.mast.core.api.service.platform.SignedDataVerifier
import dev.nightjar.mast.core.api.service.platform.Verification
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64

/**
 * Checks detached Ed25519 signatures of data files against the public keys built into the app.
 *
 * File format, as the build writes it: next to each data file a `<file>.sig` file holds the raw
 * 64-byte Ed25519 signature (RFC 8032, pure Ed25519, no pre-hash).
 *
 * Keys:
 * - The release data key is a resource of this module, `security/data-release.pub`. It is always
 *   trusted, with the key ID [RELEASE_KEY_ID].
 * - The debug data key is created once per checkout and the build puts it in the APK asset
 *   `security/data-signing.pub`. It cannot be a committed resource. The app passes that asset
 *   text to [fromResources] in debug builds only, and the key gets the ID [BUILD_KEY_ID].
 *
 * Results:
 * - [Verification.Valid] when one trusted key verifies the signature.
 * - [Verification.Invalid] for a signature that matches no trusted key (also a file signed by an
 *   unknown key or a changed file), a missing `.sig` file, a signature that is not 64 bytes, or
 *   when no key is built in.
 * - [Verification.Unreadable] when the data file or the signature file exists but cannot be read.
 *
 * The verifier uses its own Ed25519 code, not the JDK provider. The JDK provider keeps the whole
 * message in memory, and the API 34 runtime does not always have it. This code streams the file
 * through SHA-512, so large data files use constant memory. Verification works on public data
 * only, so it does not need constant-time arithmetic.
 *
 * @since apiLevel 1
 */
public class SignedDataVerifierImpl(
    keys: List<TrustedKey>,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SignedDataVerifier {

    private val keys: List<TrustedKey> = keys.distinctBy { it.encoded.toList() }

    /** The IDs of the trusted keys, in check order. */
    public val keyIds: List<String> get() = keys.map { it.id }

    /**
     * A public key that the verifier trusts.
     *
     * @property id The key ID that [Verification.Valid] reports.
     */
    public class TrustedKey private constructor(
        public val id: String,
        internal val encoded: ByteArray,
        internal val point: Ed25519.Point,
    ) {
        public companion object {
            private const val SPKI_BYTES = 44
            private val SPKI_PREFIX = byteArrayOf(
                0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
            )

            /** The largest key text accepted, in characters. */
            public const val MAX_KEY_TEXT: Int = 1024

            /**
             * Reads a key from base64 SubjectPublicKeyInfo text (the format of the build's
             * `.pub` files). White space is ignored. Returns null for text that is not a valid
             * Ed25519 public key.
             */
            public fun fromSpkiBase64(id: String, text: String): TrustedKey? {
                if (id.isBlank() || text.length > MAX_KEY_TEXT) return null
                val der = try {
                    Base64.getDecoder().decode(text.filterNot { it.isWhitespace() })
                } catch (e: IllegalArgumentException) {
                    return null
                }
                if (der.size != SPKI_BYTES) return null
                if (!der.copyOfRange(0, SPKI_PREFIX.size).contentEquals(SPKI_PREFIX)) return null
                return fromRaw(id, der.copyOfRange(SPKI_PREFIX.size, SPKI_BYTES))
            }

            /** Reads a raw 32-byte Ed25519 public key. Returns null if it is not a curve point. */
            public fun fromRaw(id: String, raw: ByteArray): TrustedKey? {
                if (id.isBlank() || raw.size != Ed25519.KEY_BYTES) return null
                val point = Ed25519.decodePoint(raw) ?: return null
                return TrustedKey(id, raw.copyOf(), point)
            }
        }
    }

    override suspend fun verify(file: File, sig: File): Verification = withContext(ioDispatcher) {
        val signature = when (val read = readSignature(sig)) {
            is SigRead.Ok -> read.bytes
            is SigRead.Failed -> return@withContext read.result
        }
        if (keys.isEmpty()) return@withContext Verification.Invalid(NO_KEYS)
        val prepared = prepare(signature) ?: return@withContext Verification.Invalid(BAD_SIGNATURE)
        try {
            file.inputStream().use { stream -> feed(stream, prepared) }
        } catch (e: FileNotFoundException) {
            return@withContext Verification.Unreadable("The data file cannot be opened: ${e.message}")
        } catch (e: IOException) {
            return@withContext Verification.Unreadable("The data file cannot be read: ${e.message}")
        } catch (e: SecurityException) {
            return@withContext Verification.Unreadable("The data file is not accessible: ${e.message}")
        }
        finish(prepared)
    }

    /** Checks [data] against the raw 64-byte [signature]. It never throws. */
    public fun verifyBytes(data: ByteArray, signature: ByteArray): Verification {
        if (signature.isEmpty()) return Verification.Invalid(MISSING_SIGNATURE)
        if (signature.size != Ed25519.SIGNATURE_BYTES) return Verification.Invalid(BAD_LENGTH)
        if (keys.isEmpty()) return Verification.Invalid(NO_KEYS)
        val prepared = prepare(signature) ?: return Verification.Invalid(BAD_SIGNATURE)
        for (check in prepared.checks) check.digest.update(data)
        return finish(prepared)
    }

    private sealed interface SigRead {
        class Ok(val bytes: ByteArray) : SigRead
        class Failed(val result: Verification) : SigRead
    }

    private fun readSignature(sig: File): SigRead {
        val bytes = try {
            if (!sig.exists()) return SigRead.Failed(Verification.Invalid(MISSING_SIGNATURE))
            // Read one byte more than a signature, so a longer file is detected without reading it all.
            sig.inputStream().use { readUpTo(it, Ed25519.SIGNATURE_BYTES + 1) }
        } catch (e: FileNotFoundException) {
            return SigRead.Failed(Verification.Unreadable("The signature file cannot be opened: ${e.message}"))
        } catch (e: IOException) {
            return SigRead.Failed(Verification.Unreadable("The signature file cannot be read: ${e.message}"))
        } catch (e: SecurityException) {
            return SigRead.Failed(Verification.Unreadable("The signature file is not accessible: ${e.message}"))
        }
        if (bytes.isEmpty()) return SigRead.Failed(Verification.Invalid(MISSING_SIGNATURE))
        if (bytes.size != Ed25519.SIGNATURE_BYTES) return SigRead.Failed(Verification.Invalid(BAD_LENGTH))
        return SigRead.Ok(bytes)
    }

    private class Check(val key: TrustedKey, val digest: MessageDigest)

    private class Prepared(val r: ByteArray, val s: BigInteger, val checks: List<Check>)

    /** Splits the signature and starts one SHA-512 per key over R || A. Null if S is out of range. */
    private fun prepare(signature: ByteArray): Prepared? {
        val r = signature.copyOfRange(0, Ed25519.KEY_BYTES)
        val s = Ed25519.littleEndian(signature.copyOfRange(Ed25519.KEY_BYTES, Ed25519.SIGNATURE_BYTES))
        if (s >= Ed25519.L) return null
        val checks = keys.map { key ->
            val digest = MessageDigest.getInstance("SHA-512")
            digest.update(r)
            digest.update(key.encoded)
            Check(key, digest)
        }
        return Prepared(r, s, checks)
    }

    private suspend fun feed(stream: InputStream, prepared: Prepared) {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = stream.read(buffer)
            if (n < 0) return
            for (check in prepared.checks) check.digest.update(buffer, 0, n)
        }
    }

    private fun finish(prepared: Prepared): Verification {
        for (check in prepared.checks) {
            val h = Ed25519.littleEndian(check.digest.digest()).mod(Ed25519.L)
            if (Ed25519.verifyEquation(prepared.r, prepared.s, h, check.key.point)) {
                return Verification.Valid(check.key.id)
            }
        }
        return Verification.Invalid(NO_MATCH)
    }

    public companion object {
        /** The key ID of the release data key. */
        public const val RELEASE_KEY_ID: String = "release"

        /** The key ID of the key that the build put in the APK (debug builds). */
        public const val BUILD_KEY_ID: String = "build"

        /** The class-path resource that holds the release data public key. */
        public const val RELEASE_KEY_RESOURCE: String = "/security/data-release.pub"

        private const val BUFFER_BYTES = 64 * 1024
        private const val NO_KEYS = "No data signing key is built in"
        private const val NO_MATCH = "The signature matches no built-in key"
        private const val MISSING_SIGNATURE = "The signature is missing"
        private const val BAD_LENGTH = "The signature is not 64 bytes"
        private const val BAD_SIGNATURE = "The signature is not a valid Ed25519 signature"

        /**
         * Makes the verifier from the built-in release key and, in debug builds, the key that the
         * build put in the APK.
         *
         * @param buildKeyText the text of the APK asset `security/data-signing.pub`. Pass it in
         *   debug builds only. Pass null in release builds. Text that is not a valid key is
         *   ignored.
         */
        public fun fromResources(
            buildKeyText: String? = null,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): SignedDataVerifierImpl {
            val keys = buildList {
                readResource(RELEASE_KEY_RESOURCE)
                    ?.let { TrustedKey.fromSpkiBase64(RELEASE_KEY_ID, it) }
                    ?.let(::add)
                buildKeyText
                    ?.let { TrustedKey.fromSpkiBase64(BUILD_KEY_ID, it) }
                    ?.let(::add)
            }
            return SignedDataVerifierImpl(keys, ioDispatcher)
        }

        private fun readResource(path: String): String? = try {
            SignedDataVerifierImpl::class.java.getResourceAsStream(path)?.use { stream ->
                String(readUpTo(stream, TrustedKey.MAX_KEY_TEXT + 1), Charsets.US_ASCII)
            }
        } catch (e: IOException) {
            null
        }

        private fun readUpTo(stream: InputStream, limit: Int): ByteArray {
            val out = ByteArray(limit)
            var total = 0
            while (total < limit) {
                val n = stream.read(out, total, limit - total)
                if (n < 0) break
                total += n
            }
            return out.copyOf(total)
        }
    }
}

/**
 * Ed25519 verification (RFC 8032, section 5.1.7) with [BigInteger] arithmetic in extended
 * coordinates. It handles public values only.
 */
internal object Ed25519 {
    const val KEY_BYTES: Int = 32
    const val SIGNATURE_BYTES: Int = 64

    private val TWO: BigInteger = BigInteger.valueOf(2)
    val P: BigInteger = TWO.pow(255).subtract(BigInteger.valueOf(19))
    val L: BigInteger = TWO.pow(252).add(BigInteger("27742317777372353535851937790883648493"))
    private val D: BigInteger =
        BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val D2: BigInteger = D.shiftLeft(1).mod(P)
    private val SQRT_M1: BigInteger = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
    private val Y_MASK: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.ONE)

    class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    private val BASE: Point = run {
        val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        val x = recoverX(y, 0) ?: error("The Ed25519 base point does not decode")
        Point(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    fun littleEndian(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())

    /** Decodes a 32-byte point. Null for a non-canonical y or a value that is not on the curve. */
    fun decodePoint(bytes: ByteArray): Point? {
        if (bytes.size != KEY_BYTES) return null
        val value = littleEndian(bytes)
        val sign = if (value.testBit(255)) 1 else 0
        val y = value.and(Y_MASK)
        val x = recoverX(y, sign) ?: return null
        return Point(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    /** Checks [S]B == R + [h]A by encoding [S]B - [h]A and comparing it with [r]. */
    fun verifyEquation(r: ByteArray, s: BigInteger, h: BigInteger, a: Point): Boolean {
        val negA = Point(P.subtract(a.x).mod(P), a.y, a.z, P.subtract(a.t).mod(P))
        val candidate = add(multiply(s, BASE), multiply(h, negA))
        return encode(candidate).contentEquals(r)
    }

    private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
        if (y >= P) return null
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val x2 = u.multiply(v.modInverse(P)).mod(P)
        if (x2.signum() == 0) return if (sign == 1) null else BigInteger.ZERO
        var x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
        if (x.multiply(x).subtract(x2).mod(P).signum() != 0) x = x.multiply(SQRT_M1).mod(P)
        if (x.multiply(x).subtract(x2).mod(P).signum() != 0) return null
        if ((if (x.testBit(0)) 1 else 0) != sign) x = P.subtract(x)
        return x
    }

    private fun add(p1: Point, p2: Point): Point {
        val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
        val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
        val c = p1.t.multiply(D2).multiply(p2.t).mod(P)
        val d = p1.z.shiftLeft(1).multiply(p2.z).mod(P)
        val e = b.subtract(a)
        val f = d.subtract(c)
        val g = d.add(c)
        val hh = b.add(a)
        return Point(e.multiply(f).mod(P), g.multiply(hh).mod(P), f.multiply(g).mod(P), e.multiply(hh).mod(P))
    }

    private fun multiply(scalar: BigInteger, point: Point): Point {
        var result = IDENTITY
        var addend = point
        for (bit in 0 until scalar.bitLength()) {
            if (scalar.testBit(bit)) result = add(result, addend)
            addend = add(addend, addend)
        }
        return result
    }

    private fun encode(point: Point): ByteArray {
        val zInv = point.z.modInverse(P)
        val x = point.x.multiply(zInv).mod(P)
        val y = point.y.multiply(zInv).mod(P)
        val value = if (x.testBit(0)) y.setBit(255) else y
        val bigEndian = value.toByteArray()
        val out = ByteArray(KEY_BYTES)
        // toByteArray is big-endian and may carry a leading sign byte or be shorter than 32 bytes.
        for (i in 0 until KEY_BYTES) {
            val src = bigEndian.size - 1 - i
            out[i] = if (src >= 0) bigEndian[src] else 0
        }
        return out
    }
}
