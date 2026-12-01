package dev.nightjar.mast.policy.triggers.wifi

import dev.nightjar.mast.core.api.model.entity.WifiFamiliarRecord
import dev.nightjar.mast.core.api.security.IdHasher
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.WifiFamiliarStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.transformLatest
import java.time.Instant
import java.time.ZoneId

/** How familiar the current Wi-Fi network is. */
enum class WifiFamiliarity {
    /** The phone has no Wi-Fi connection. Neither Wi-Fi overlay is active. */
    OFF,

    /** The phone used this network (same BSSID hash and SSID hash) on at least 3 separate days. */
    FAMILIAR,

    /** The phone has a Wi-Fi connection to a network that is not familiar. */
    UNFAMILIAR,

    /**
     * NightJar cannot tell: the system hides the BSSID or SSID (no location permission), the
     * callback failed, or the store failed. It counts as not familiar, never as familiar.
     */
    UNKNOWN,
}

/**
 * Learns which Wi-Fi networks are familiar and tells the familiarity of the current one.
 *
 * - The user never marks a network. A network is familiar after the phone used it on at least
 *   [WifiFamiliarRecord.FAMILIAR_DAYS] separate calendar days.
 * - Familiarity is keyed by the BSSID hash and the SSID hash together: a network with a known
 *   SSID but another access point is not familiar, and neither is a known access point that now
 *   sends another SSID. The days of that other SSID are not counted on the known record.
 * - Each connection marks the local calendar day once. A connection that stays up past midnight
 *   marks the new day too.
 * - The BSSID and SSID are hashed with the per-install key at once; only the hashes reach the
 *   store. A hash failure or a store failure gives [WifiFamiliarity.UNKNOWN].
 *
 * [familiarity] is shared: the trusted and the untrusted trigger use one network callback.
 *
 * @param source The Wi-Fi connection.
 * @param store The learned networks.
 * @param hasher The per-install keyed hash.
 * @param clock The wall clock, for the calendar day.
 * @param scope Where the shared flow runs while a trigger collects it.
 * @param zone The time zone of the calendar day.
 */
class WifiFamiliarityMonitor(
    private val source: WifiLinkSource,
    private val store: WifiFamiliarStore,
    private val hasher: IdHasher,
    private val clock: Clock,
    scope: CoroutineScope,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    /** The familiarity now, then each change. */
    val familiarity: SharedFlow<WifiFamiliarity> = evaluate()
        .shareIn(scope, SharingStarted.WhileSubscribed(), replay = 1)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun evaluate(): Flow<WifiFamiliarity> = source.links()
        .catch { e ->
            NjLog.w(TAG, "The Wi-Fi source failed.", e)
            emit(WifiLink.Unknown)
        }
        .transformLatest { link ->
            when (link) {
                WifiLink.Disconnected -> emit(WifiFamiliarity.OFF)
                WifiLink.Unknown -> emit(WifiFamiliarity.UNKNOWN)
                is WifiLink.Connected -> emitAll(connected(link))
            }
        }
        .distinctUntilChanged()

    /** The familiarity of [link] now, and again at each local midnight while it stays connected. */
    private fun connected(link: WifiLink.Connected): Flow<WifiFamiliarity> = flow {
        val bssid = link.bssid
        val ssid = link.ssid
        if (bssid == null || ssid == null) {
            emit(WifiFamiliarity.UNKNOWN)
            return@flow
        }
        val hashes = hashes(bssid, ssid)
        if (hashes == null) {
            emit(WifiFamiliarity.UNKNOWN)
            return@flow
        }
        while (true) {
            emit(mark(hashes.first, hashes.second))
            delay(untilNextDayMs())
        }
    }

    private fun hashes(bssid: String, ssid: String): Pair<String, String>? = try {
        hasher.hashHex(BSSID_DOMAIN + bssid) to hasher.hashHex(SSID_DOMAIN + ssid)
    } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
        NjLog.w(TAG, "The Wi-Fi network could not be hashed.", e)
        null
    }

    /**
     * Marks today for the network and returns its familiarity. When the access point is known with
     * another SSID, nothing is marked: the days of one network never count for another network that
     * uses the same BSSID, for example a fake access point that copies it.
     */
    private suspend fun mark(bssidHash: String, ssidHash: String): WifiFamiliarity {
        val day = today() ?: return WifiFamiliarity.UNKNOWN
        val record = try {
            val known = store.get(bssidHash)
            if (known != null && known.ssidHash != ssidHash) return WifiFamiliarity.UNFAMILIAR
            store.markDay(bssidHash, ssidHash, day)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The Wi-Fi day could not be stored.", e)
            return WifiFamiliarity.UNKNOWN
        }
        return familiarityOf(record, bssidHash, ssidHash)
    }

    /** Today as days since the epoch in the local zone, or null for a clock before the epoch. */
    private fun today(): Long? {
        val day = localDate(clock.wallMs())?.toEpochDay() ?: return null
        return day.takeIf { it >= 0 }
    }

    private fun localDate(wallMs: Long) = try {
        Instant.ofEpochMilli(wallMs).atZone(zone()).toLocalDate()
    } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
        null
    }

    /** The milliseconds until the next local midnight; at least one second, at most one day. */
    private fun untilNextDayMs(): Long {
        val now = clock.wallMs()
        val next = try {
            val zoneId = zone()
            Instant.ofEpochMilli(now).atZone(zoneId).toLocalDate().plusDays(1)
                .atStartOfDay(zoneId).toInstant().toEpochMilli()
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            now + DAY_MS
        }
        return (next - now).coerceIn(MIN_WAIT_MS, DAY_MS)
    }

    companion object {
        private const val TAG: String = "WifiFamiliarity"
        private const val BSSID_DOMAIN: String = "wifi.bssid:"
        private const val SSID_DOMAIN: String = "wifi.ssid:"
        private const val DAY_MS: Long = 86_400_000L
        private const val MIN_WAIT_MS: Long = 1_000L

        /**
         * The familiarity of the network with [bssidHash] and [ssidHash], given its [record]. A
         * record of another access point, or with another SSID hash, is not familiar.
         */
        fun familiarityOf(
            record: WifiFamiliarRecord?,
            bssidHash: String,
            ssidHash: String,
        ): WifiFamiliarity = when {
            record == null -> WifiFamiliarity.UNFAMILIAR
            record.bssidHash != bssidHash || record.ssidHash != ssidHash -> WifiFamiliarity.UNFAMILIAR
            record.familiar -> WifiFamiliarity.FAMILIAR
            else -> WifiFamiliarity.UNFAMILIAR
        }
    }
}
