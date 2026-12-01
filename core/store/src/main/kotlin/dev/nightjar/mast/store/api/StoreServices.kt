package dev.nightjar.mast.store.api

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Pins time ranges and events so retention keeps them. */
interface PinRepository {
    /** Pins the evidence window of an incident. A null [simId] covers all SIMs. Returns the pin id. */
    suspend fun pinIncidentWindow(incidentId: Long, fromMs: Long, toMs: Long, simId: Long? = null): Long

    /** Pins a range for the user. A null [simId] covers all SIMs. Returns the pin id. */
    suspend fun pinRange(fromMs: Long, toMs: Long, simId: Long? = null): Long

    /** Pins single events to an incident (evidence-only pins). */
    suspend fun pinEvents(incidentId: Long, eventIds: Collection<Long>)

    /** Removes a pin. Returns false when no such pin exists. */
    suspend fun unpin(pinId: Long): Boolean

    /** True when a pin covers the time for the SIM. */
    suspend fun isPinned(tsMs: Long, simId: Long? = null): Boolean

    /** All pins, ordered by start. */
    fun observePins(): Flow<List<PinRow>>
}

/**
 * Encrypts app files with AES-256-GCM, streaming, with a file key wrapped by the Android Keystore.
 * The plaintext never touches disk.
 */
interface EncryptedFiles {
    /** Opens [file] for writing. Bytes written to the stream are stored encrypted. */
    fun sink(file: File): OutputStream

    /**
     * Opens [file] for reading and returns the plaintext. A file that fails authentication throws
     * [java.io.IOException] at the latest when the stream reaches its end.
     */
    fun source(file: File): InputStream
}

/**
 * Keyed hashes of identifiers with a per-install secret wrapped by the Android Keystore.
 *
 * Each result is HMAC-SHA256 over the normalized input, in lower-case hex, cut to the first
 * [HASH_LENGTH] characters. The raw identifier is never stored.
 */
interface IdentifierHasher {
    /** Hash of an ICCID for `sims.iccid_hash`. Spaces and dashes are removed and letters upper-cased first. */
    fun iccidHash(iccid: String): String

    /** Hash of a BSSID for `wifi_familiar.bssid_hash`. The BSSID is lower-cased first. */
    fun bssidHash(bssid: String): String

    /** Hash of an SSID for `wifi_familiar.ssid_hash`. The SSID is used as is. */
    fun ssidHash(ssid: String): String

    companion object {
        const val HASH_LENGTH: Int = 32

        /** The normalized ICCID that [iccidHash] hashes. */
        fun normalizeIccid(iccid: String): String = iccid.filterNot { it == ' ' || it == '-' }.uppercase()

        /** The last 4 characters of the normalized ICCID, for `sims.iccid_tail`. */
        fun iccidTail(iccid: String): String = normalizeIccid(iccid).takeLast(4)
    }
}

/** Health of the database. */
interface StoreHealth {
    enum class State { OPEN, RECOVERING, CORRUPT }

    val state: StateFlow<State>
}
