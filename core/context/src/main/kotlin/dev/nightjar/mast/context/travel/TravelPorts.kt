package dev.nightjar.mast.context.travel

import dev.nightjar.mast.context.twog.OwnFix
import dev.nightjar.mast.dal.api.plugin.SimSlot

/** The limits of the travel context. */
object TravelTiming {
    const val SECOND_NS: Long = 1_000_000_000L
    const val MINUTE_NS: Long = 60L * SECOND_NS

    /** The shortest time with airplane mode or no service before a return can be an arrival. */
    const val MIN_OFF_NS: Long = 30L * MINUTE_NS

    /** How long the arrival gate stays open after service returns. */
    const val ARRIVAL_WINDOW_NS: Long = 30L * MINUTE_NS

    /** The shortest distance from the last fix that makes a return on the same country an arrival. */
    const val MIN_DISTANCE_KM: Double = 300.0

    /** How long after service returns the distance check waits for a new position fix. */
    const val FIX_WAIT_NS: Long = 10L * MINUTE_NS

    /** The oldest position fix that counts as the current position. */
    const val MAX_FIX_AGE_MS: Long = 10L * 60_000L

    /** Allowed clock difference between a finding and the travel state. */
    const val CLOCK_SKEW_NS: Long = 5L * SECOND_NS

    /** Two events closer than this are the same moment, for the repeated identity request rule. */
    const val SAME_MOMENT_NS: Long = 2L * SECOND_NS

    /** The mobile country code of networks on aircraft and ships. */
    const val ON_BOARD_MCC: String = "901"

    /**
     * Near the border: the position fix is at most this far from a fix that the phone took on its
     * home network.
     */
    const val BORDER_RADIUS_KM: Double = 50.0

    /** The oldest home-network fix that the border check uses. */
    const val HOME_ANCHOR_MAX_AGE_MS: Long = 24L * 60 * 60_000L

    /** The most identity requests kept for each SIM during one arrival window. */
    const val MAX_IDENTITY_REQUESTS: Int = 32
}

/** Why the arrival gate opened. */
enum class ArrivalReason(val key: String) {
    /** Service returned on a different mobile country code. */
    NEW_COUNTRY("new_country"),

    /** Service returned at least [TravelTiming.MIN_DISTANCE_KM] from the last position fix. */
    FAR_AWAY("far_away"),
}

/**
 * One "Arrived" entry for the timeline. Its level is Info: it explains later events and never
 * raises a verdict.
 *
 * The text is [TITLE_KEY] with the place: [placeName] when known, else [PLACE_FALLBACK_KEY] with
 * the mobile country code. The entry holds no position.
 *
 * @property sim the SIM that saw the return first.
 * @property atWallMs the wall-clock time when service returned.
 * @property atElapsedNs the elapsed time when service returned.
 * @property mcc the mobile country code after the return.
 * @property placeName the place, when a namer knows it: a country or city name, or an ISO 3166
 *   region code that the timeline turns into a country name when it shows the row.
 * @property reason why the gate opened.
 * @property offMinutes how long the phone was without service.
 */
data class ArrivalEntry(
    val sim: SimSlot,
    val atWallMs: Long,
    val atElapsedNs: Long,
    val mcc: String,
    val placeName: String?,
    val reason: ArrivalReason,
    val offMinutes: Long,
) {
    companion object {
        /** "Arrived · <place>". */
        const val TITLE_KEY: String = "travel_arrived"

        /** The place text when no name is known: the mobile country code. */
        const val PLACE_FALLBACK_KEY: String = "travel_place_country_code"
    }
}

/** Writes the "Arrived" entries to the timeline. A failed write throws. */
fun interface ArrivalTimeline {
    suspend fun record(entry: ArrivalEntry)
}

/**
 * Names the place of an arrival: a country or a city. It must use only data on the phone.
 * It returns null when it does not know the place.
 */
fun interface ArrivalPlaceNamer {
    suspend fun name(mcc: String, fix: OwnFix?): String?

    companion object {
        /** Knows no place, so the timeline shows the mobile country code. */
        val NONE: ArrivalPlaceNamer = ArrivalPlaceNamer { _, _ -> null }
    }
}

/**
 * Tells if a position fix is inside the home country, from region data on the phone. It returns
 * null when it does not know. Without it, the border check uses the fixes that the phone took on
 * its home network.
 */
fun interface HomeCountryArea {
    suspend fun inside(fix: OwnFix, homeMcc: String): Boolean?
}
