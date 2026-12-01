package dev.nightjar.mast.store.radio

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.nightjar.mast.store.api.TwoGPresenceRow
import dev.nightjar.mast.store.api.WifiFamiliarRow

/** The `two_g_presence` table: learned answer to "is 2G normal for this network at this place". */
@Entity(tableName = "two_g_presence", primaryKeys = ["plmn", "place_key"])
data class TwoGPresenceEntity(
    /** Serving network as "mcc-mnc". */
    @ColumnInfo(name = "plmn") val plmn: String,
    /** Same place key as the own-history tower trust. */
    @ColumnInfo(name = "place_key") val placeKey: String,
    /** Separate days this network's 2G cells were used here with no incident. */
    @ColumnInfo(name = "days_seen", defaultValue = "0") val daysSeen: Int,
    /** Local day number (days since epoch). */
    @ColumnInfo(name = "first_day") val firstDay: Long?,
    @ColumnInfo(name = "last_day") val lastDay: Long?,
    /** True when this network's secured LTE cells here advertise 2G neighbours. */
    @ColumnInfo(name = "sib_geran_seen", defaultValue = "0") val sibGeranSeen: Boolean,
    @ColumnInfo(name = "last_incident_ms") val lastIncidentMs: Long?,
)

/** The `wifi_familiar` table: Wi-Fi networks the phone used on separate days. */
@Entity(
    tableName = "wifi_familiar",
    indices = [Index(name = "idx_wifi_familiar_ssid", value = ["ssid_hash"])],
)
data class WifiFamiliarEntity(
    /** Keyed hash of the BSSID with the per-install secret. Never the raw BSSID. */
    @PrimaryKey @ColumnInfo(name = "bssid_hash") val bssidHash: String,
    /** Keyed hash of the SSID with the per-install secret. Never the raw SSID. */
    @ColumnInfo(name = "ssid_hash") val ssidHash: String,
    /** Familiar at 3 or more. */
    @ColumnInfo(name = "days_seen", defaultValue = "0") val daysSeen: Int,
    /** Local day number (days since epoch). */
    @ColumnInfo(name = "first_day") val firstDay: Long,
    @ColumnInfo(name = "last_day") val lastDay: Long,
)

internal fun TwoGPresenceRow.toEntity() = TwoGPresenceEntity(
    plmn = plmn,
    placeKey = placeKey,
    daysSeen = daysSeen,
    firstDay = firstDay,
    lastDay = lastDay,
    sibGeranSeen = sibGeranSeen,
    lastIncidentMs = lastIncidentMs,
)

internal fun TwoGPresenceEntity.toRow() = TwoGPresenceRow(
    plmn = plmn,
    placeKey = placeKey,
    daysSeen = daysSeen,
    firstDay = firstDay,
    lastDay = lastDay,
    sibGeranSeen = sibGeranSeen,
    lastIncidentMs = lastIncidentMs,
)

internal fun WifiFamiliarRow.toEntity() = WifiFamiliarEntity(
    bssidHash = bssidHash,
    ssidHash = ssidHash,
    daysSeen = daysSeen,
    firstDay = firstDay,
    lastDay = lastDay,
)

internal fun WifiFamiliarEntity.toRow() = WifiFamiliarRow(
    bssidHash = bssidHash,
    ssidHash = ssidHash,
    daysSeen = daysSeen,
    firstDay = firstDay,
    lastDay = lastDay,
)
