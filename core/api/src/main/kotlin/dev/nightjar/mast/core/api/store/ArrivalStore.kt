package dev.nightjar.mast.core.api.store

import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * One time when the phone arrived in a new place, as the timeline shows it.
 *
 * The record holds no position. The place is a country or city name, or null when the phone does
 * not know one.
 *
 * @property atMs When service came back, in UTC epoch milliseconds.
 * @property sim The SIM that saw service return first.
 * @property mcc The mobile country code after the return.
 * @property placeName The place: an ISO 3166 region code (two capital letters), which the reader
 *   shows as a country name in the language of the phone, or a city or country name, or null.
 * @property reason Why the arrival gate opened: `new_country` or `far_away`.
 * @property offMinutes How many minutes the phone was without service.
 * @since apiLevel 1
 */
public data class ArrivalRecord(
    public val atMs: Long,
    public val sim: SimSlot,
    public val mcc: String,
    public val placeName: String?,
    public val reason: String,
    public val offMinutes: Long,
) {
    init {
        require(atMs >= 0) { "An arrival time cannot be negative: $atMs" }
        require(mcc.isNotBlank()) { "An arrival needs a mobile country code." }
        require(offMinutes >= 0) { "The time without service cannot be negative: $offMinutes" }
    }
}

/**
 * The store of arrival records for the timeline.
 *
 * @since apiLevel 1
 */
public interface ArrivalStore {
    /** Stores [record]. A failed write throws. */
    public suspend fun add(record: ArrivalRecord)

    /** The arrivals from [fromMs] (inclusive) to [toMs] (exclusive), oldest first. */
    public suspend fun between(fromMs: Long, toMs: Long): List<ArrivalRecord>
}
