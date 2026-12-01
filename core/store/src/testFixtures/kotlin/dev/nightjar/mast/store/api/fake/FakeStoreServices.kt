package dev.nightjar.mast.store.api.fake

import dev.nightjar.mast.store.api.EncryptedFiles
import dev.nightjar.mast.store.api.IdentifierHasher
import dev.nightjar.mast.store.api.PinDao
import dev.nightjar.mast.store.api.PinReason
import dev.nightjar.mast.store.api.PinRepository
import dev.nightjar.mast.store.api.PinRow
import dev.nightjar.mast.store.api.PinnedEventRow
import dev.nightjar.mast.store.api.StoreHealth
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** [PinRepository] over a [PinDao]. [clock] gives `createdMs`. */
class FakePinRepository(
    private val pinDao: PinDao = FakePinDao(),
    private val clock: () -> Long = { 0L },
) : PinRepository {
    override suspend fun pinIncidentWindow(incidentId: Long, fromMs: Long, toMs: Long, simId: Long?): Long =
        pinDao.insertPin(PinRow(0, incidentId, fromMs, toMs, simId, PinReason.INCIDENT_WINDOW, clock()))

    override suspend fun pinRange(fromMs: Long, toMs: Long, simId: Long?): Long =
        pinDao.insertPin(PinRow(0, null, fromMs, toMs, simId, PinReason.USER, clock()))

    override suspend fun pinEvents(incidentId: Long, eventIds: Collection<Long>) =
        pinDao.insertPinnedEvents(eventIds.map { PinnedEventRow(incidentId, it) })

    override suspend fun unpin(pinId: Long): Boolean = pinDao.deletePin(pinId)

    override suspend fun isPinned(tsMs: Long, simId: Long?): Boolean =
        pinDao.pinsOverlapping(tsMs, tsMs + 1).any { it.covers(tsMs, simId) }

    override fun observePins(): Flow<List<PinRow>> = pinDao.observePins()
}

/**
 * [EncryptedFiles] with real AES-256-GCM and a random key held in memory, so files written by one
 * instance can be read only by the same instance. File layout: 12-byte nonce, then ciphertext and tag.
 * The fake buffers each file in memory; the real one streams.
 */
class FakeEncryptedFiles(private val random: SecureRandom = SecureRandom()) : EncryptedFiles {
    private val key = SecretKeySpec(ByteArray(KEY_BYTES).also(random::nextBytes), "AES")

    override fun sink(file: File): OutputStream = object : ByteArrayOutputStream() {
        private var closed = false

        override fun close() {
            if (closed) return
            closed = true
            val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
            file.outputStream().use {
                it.write(nonce)
                it.write(cipher.doFinal(toByteArray()))
            }
        }
    }

    override fun source(file: File): InputStream {
        val bytes = file.readBytes()
        if (bytes.size < NONCE_BYTES) throw IOException("Encrypted file is too short")
        val input = DataInputStream(bytes.inputStream())
        val nonce = ByteArray(NONCE_BYTES).also(input::readFully)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        val plain = try {
            cipher.doFinal(bytes, NONCE_BYTES, bytes.size - NONCE_BYTES)
        } catch (e: GeneralSecurityException) {
            throw IOException("Encrypted file failed authentication", e)
        }
        return plain.inputStream()
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BYTES = 32
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
    }
}

/** [IdentifierHasher] with HMAC-SHA256 and a fixed secret, so results are stable across tests. */
class FakeIdentifierHasher(secret: ByteArray = "nightjar-test-secret".toByteArray()) : IdentifierHasher {
    private val key = SecretKeySpec(secret.copyOf(), "HmacSHA256")

    override fun iccidHash(iccid: String): String = hmac(IdentifierHasher.normalizeIccid(iccid))

    override fun bssidHash(bssid: String): String = hmac(bssid.lowercase())

    override fun ssidHash(ssid: String): String = hmac(ssid)

    private fun hmac(value: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        val digest = mac.doFinal(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(IdentifierHasher.HASH_LENGTH)
    }
}

/** [StoreHealth] whose state a test sets directly. */
class FakeStoreHealth(initial: StoreHealth.State = StoreHealth.State.OPEN) : StoreHealth {
    private val mutable = MutableStateFlow(initial)

    override val state: StateFlow<StoreHealth.State> = mutable

    fun set(state: StoreHealth.State) {
        mutable.value = state
    }
}
