package dev.nightjar.mast.store.api

// Rows of the radio-history tables.

/** One `cells` row: the aggregate of one cell key. */
data class CellRow(
    /** Frozen cell key format: see [CellKey]. */
    val cellKey: String,
    /** "gsm", "umts", "lte" or "nr". */
    val netType: String,
    val mcc: Int? = null,
    val mnc: Int? = null,
    val tacLac: Long? = null,
    /** CI, ECI or NCI. */
    val cid: Long? = null,
    val pci: Int? = null,
    val arfcn: Int? = null,
    val band: String? = null,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val servingCount: Int = 0,
    val neighbourCount: Int = 0,
    /** Centroid of own location fixes while serving. */
    val approxLat: Double? = null,
    val approxLon: Double? = null,
    val approxAccM: Double? = null,
    val lastRsrp: Double? = null,
    val incidentCount: Int = 0,
    /** Withdrawn column. Always null. */
    val towerListed: Boolean? = null,
)

/** One `cell_sightings` row. */
data class CellSightingRow(
    val id: Long = 0,
    val tsMs: Long,
    val simId: Long? = null,
    val cellKey: String,
    /** "serving" or "neighbour". */
    val role: String,
    val rsrp: Double? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val accM: Double? = null,
)

/** One `cell_samples` row: the serving cell, sampled every 1 s (screen on) or 5 s. */
data class CellSampleRow(
    val id: Long = 0,
    val tsMs: Long,
    val simId: Long,
    val netType: String,
    val band: String? = null,
    val arfcn: Int? = null,
    val pci: Int? = null,
    val cellKey: String? = null,
    val tac: Long? = null,
    /** NR: SS-RSRP. */
    val rsrp: Double? = null,
    /** NR: SS-RSRQ. */
    val rsrq: Double? = null,
    /** NR: SS-SINR. */
    val sinr: Double? = null,
    val ta: Int? = null,
    /** "none", "nsa" or "sa". */
    val nrState: String? = null,
    val screenOn: Boolean,
)

/** One `cell_sample_rollups` row: one SIM, one minute. */
data class CellSampleRollupRow(
    val simId: Long,
    val minuteMs: Long,
    /** Dominant cell in the minute. */
    val cellKey: String? = null,
    /** Dominant network type in the minute. */
    val netType: String? = null,
    /** JSON object of seconds per network type, for example {"lte":42,"nr":18}. */
    val netTypeSeconds: String,
    val rsrpMin: Double? = null,
    val rsrpMean: Double? = null,
    val rsrpMax: Double? = null,
    val rsrqMin: Double? = null,
    val rsrqMean: Double? = null,
    val rsrqMax: Double? = null,
    val sinrMin: Double? = null,
    val sinrMean: Double? = null,
    val sinrMax: Double? = null,
    val taMin: Int? = null,
    val taMax: Int? = null,
    val sampleCount: Int,
)

/** One `neighbour_reports` row. */
data class NeighbourReportRow(
    val id: Long = 0,
    val tsMs: Long,
    val simId: Long,
    val servingCellKey: String? = null,
    /** Packed list of network type, ARFCN, PCI, RSRP, RSRQ and optional cell key. */
    val neighbours: Blob,
)

/** One `sib_neighbour_lists` row: the neighbours a serving cell advertises. */
data class SibNeighbourListRow(
    val id: Long = 0,
    val tsMs: Long,
    val simId: Long,
    val servingCellKey: String,
    /** Packed list of network type, ARFCN and optional PCI. Empty means "no neighbours advertised". */
    val advertised: Blob,
)

/** One `location_fixes` row: an own location fix. */
data class LocationFixRow(
    val id: Long = 0,
    val tsMs: Long,
    val lat: Double,
    val lon: Double,
    val accM: Double? = null,
    val speedMps: Double? = null,
    /** "gps" or "passive". */
    val provider: String,
    val moving: Boolean,
)

/** One `modem_rates` row: message counts for at most one minute. */
data class ModemRateRow(
    val tsMs: Long,
    /** -1 means modem-wide. */
    val simId: Long = MODEM_WIDE,
    /** Message class, for example "diag_total". */
    val msgClass: String,
    val count: Int,
    val bytes: Long,
) {
    companion object {
        /** The [simId] of a modem-wide row. */
        const val MODEM_WIDE: Long = -1
    }
}

/** One `modem_rate_rollups` row: message counts for one minute. */
data class ModemRateRollupRow(
    val minuteMs: Long,
    val simId: Long = ModemRateRow.MODEM_WIDE,
    val msgClass: String,
    val count: Int,
    val bytes: Long,
)

/** One `modem_restarts` row. */
data class ModemRestartRow(
    val id: Long = 0,
    val tsMs: Long,
    /** Restart reason or crash-dump summary. */
    val reason: String? = null,
    val ssrCount: Int? = null,
    val cellKey: String? = null,
    /** Bridge ring crash marker. */
    val crashMarkerRef: Long? = null,
    val eventId: Long? = null,
)

/** One `monitoring_gaps` row: a time when NightJar could not see the modem. */
data class MonitoringGapRow(
    val id: Long = 0,
    val startMs: Long,
    /** Null while the gap is open. */
    val endMs: Long? = null,
    /** See [GapCause]. */
    val cause: String,
    val simId: Long? = null,
)

/** Cause keys of [MonitoringGapRow.cause]. */
object GapCause {
    const val BRIDGE_DOWN: String = "bridge_down"
    const val APP_KILLED: String = "app_killed"
    const val REBOOT: String = "reboot"
    const val WRITER_OVERFLOW: String = "writer_overflow"
    const val MASK_LOST: String = "mask_lost"
    const val MONITORING_OFF: String = "monitoring_off"
    const val QDB_MISMATCH: String = "qdb_mismatch"
    const val DB_RECOVERY: String = "db_recovery"

    /** The SIM had no service: the last serving sample must not stretch over it. */
    const val NO_SERVICE: String = "no_service"
}

/** One `net_type_spans` row: data for the network-type strip. */
data class NetTypeSpanRow(
    val id: Long = 0,
    val simId: Long,
    val startMs: Long,
    /** Null while the span is open. */
    val endMs: Long? = null,
    /** "nr", "lte", "umts", "gsm" or "none". */
    val netType: String,
    val nrState: String? = null,
    /** "on", "off" or "unknown". */
    val cipher: String? = null,
    val cellKey: String? = null,
)

/** One `two_g_presence` row: learned 2G presence for one network at one place. */
data class TwoGPresenceRow(
    /** Serving network as "mcc-mnc". */
    val plmn: String,
    /** Same place key as the own-history tower trust. */
    val placeKey: String,
    /** Separate days this network's 2G cells were used here with no incident. */
    val daysSeen: Int = 0,
    /** Local day number (days since epoch). */
    val firstDay: Long? = null,
    val lastDay: Long? = null,
    /** True when this network's secured LTE cells here advertise 2G neighbours. */
    val sibGeranSeen: Boolean = false,
    val lastIncidentMs: Long? = null,
)

/** One `wifi_familiar` row: a Wi-Fi network used on separate days. */
data class WifiFamiliarRow(
    /** Keyed hash of the BSSID. Never the raw BSSID. */
    val bssidHash: String,
    /** Keyed hash of the SSID. Never the raw SSID. */
    val ssidHash: String,
    val daysSeen: Int = 0,
    /** Local day number (days since epoch). */
    val firstDay: Long,
    val lastDay: Long,
) {
    /** True when the network was used on [FAMILIAR_DAYS] or more separate days. */
    val familiar: Boolean get() = daysSeen >= FAMILIAR_DAYS

    companion object {
        /** Separate days of use after which a Wi-Fi network is familiar. */
        const val FAMILIAR_DAYS: Int = 3
    }
}
