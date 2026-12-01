package dev.nightjar.mast.app.wiring.correlation

import android.content.Context
import android.telephony.TelephonyManager
import dev.nightjar.mast.context.travel.ArrivalEntry
import dev.nightjar.mast.context.travel.ArrivalPlaceNamer
import dev.nightjar.mast.context.travel.ArrivalTimeline
import dev.nightjar.mast.context.twog.OwnFix
import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.core.api.store.ArrivalStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

/**
 * Writes the "Arrived" entries of the travel context to the arrival store, which the timeline reads.
 * The record holds the country code and the place, never a position.
 *
 * A write that fails reaches the caller as the port requires, and the travel context keeps its
 * arrival window and counts the failure. The entry is not lost: it is parked (at most
 * [MAX_PARKED], the oldest goes first) and written at the next event that can change the outcome:
 * the next [record] call, or a call of [flushParked] (the app starts a flush at each resume event,
 * for example after a store recovery). No timer tries the write again. A cancelled write stops at
 * once.
 */
internal class StoreArrivalTimeline(
    private val store: ArrivalStore,
) : ArrivalTimeline {
    private val lock = Mutex()
    private val parked = ArrayDeque<ArrivalRecord>()

    /** The parked entries that were dropped because the park was full. */
    @Volatile
    var droppedParked: Long = 0L
        private set

    /** The number of entries that wait for a write. */
    val parkedCount: Int get() = parked.size

    /** Writes the parked entries, oldest first. It stops at the first write that fails and keeps the rest. */
    suspend fun flushParked() {
        lock.withLock { flushLocked() }
    }

    private suspend fun flushLocked() {
        while (true) {
            val head = parked.firstOrNull() ?: return
            try {
                store.add(head)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                return
            }
            parked.removeFirst()
        }
    }

    override suspend fun record(entry: ArrivalEntry) {
        val record = ArrivalRecord(
            atMs = entry.atWallMs.coerceAtLeast(0L),
            sim = entry.sim,
            mcc = entry.mcc,
            placeName = entry.placeName,
            reason = entry.reason.key,
            offMinutes = entry.offMinutes.coerceAtLeast(0L),
        )
        lock.withLock {
            // Older entries first. A flush that fails leaves them parked.
            flushLocked()
            try {
                store.add(record)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                parked.addLast(record)
                while (parked.size > MAX_PARKED) {
                    parked.removeFirst()
                    droppedParked++
                }
                throw e
            }
        }
    }

    internal companion object {
        /** The most entries that wait for a write. */
        const val MAX_PARKED = 32
    }
}

/**
 * Names the country of an arrival as an ISO 3166 region code, from the country that the phone
 * reports for its serving network. The timeline turns the code into a country name in the language
 * of the phone when it shows the row, so a change of language also changes old rows.
 *
 * The phone can report the country of the network it just left for a short time after a flight. So
 * the name is given only when the phone's own serving operator has the mobile country code of the
 * arrival; otherwise, and on any failure, it gives null and the timeline shows the country code.
 * It uses data on the phone only, needs no permission and sends nothing.
 *
 * @param servingIso the region code that the phone reports for its serving network, when the
 *   serving operator has the mobile country code it is given; null otherwise. Must be quick.
 */
internal class TelephonyArrivalPlaceNamer(
    private val servingIso: (mcc: String) -> String?,
) : ArrivalPlaceNamer {

    constructor(context: Context) : this(servingIso = { mcc -> serving(context, mcc) })

    override suspend fun name(mcc: String, fix: OwnFix?): String? {
        val iso = try {
            servingIso(mcc)
        } catch (_: RuntimeException) {
            return null
        }
        return iso?.trim()?.uppercase(Locale.ROOT)?.takeIf { REGION.matches(it) }
    }

    private companion object {
        val REGION = Regex("[A-Z]{2}")

        fun serving(context: Context, mcc: String): String? {
            val telephony = context.getSystemService(TelephonyManager::class.java) ?: return null
            val operator = telephony.networkOperator.orEmpty()
            if (operator.length < MCC_LENGTH || operator.substring(0, MCC_LENGTH) != mcc) return null
            return telephony.networkCountryIso
        }

        const val MCC_LENGTH = 3
    }
}

/**
 * The display name of a region code in [locale], or null when the text is not a region code or the
 * system has no name for it. A text that is not a region code is a place name and the caller keeps
 * it as it is.
 */
internal fun regionDisplayName(code: String, locale: Locale): String? {
    if (code.length != REGION_CODE_LENGTH || !code.all { it in 'A'..'Z' } || code !in ISO_COUNTRIES) return null
    val name = Locale.Builder().setRegion(code).build().getDisplayCountry(locale)
    return name.takeIf { it.isNotBlank() && it != code }
}

private const val REGION_CODE_LENGTH = 2

/** The assigned ISO 3166 region codes. The system names an unassigned code "Unknown Region". */
private val ISO_COUNTRIES: Set<String> by lazy { Locale.getISOCountries().toSet() }
