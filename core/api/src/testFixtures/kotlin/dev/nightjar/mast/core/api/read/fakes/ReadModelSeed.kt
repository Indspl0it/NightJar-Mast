package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AllowedRow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.CheckDetail
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.DetectorRow
import dev.nightjar.mast.core.api.read.DetectorSource
import dev.nightjar.mast.core.api.read.DetectorState
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.HexCell
import dev.nightjar.mast.core.api.read.HourBand
import dev.nightjar.mast.core.api.read.HourCount
import dev.nightjar.mast.core.api.read.IdentityRateBaseline
import dev.nightjar.mast.core.api.read.MapPathLimits
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.NetTypeTime
import dev.nightjar.mast.core.api.read.NormalBand
import dev.nightjar.mast.core.api.read.PathPoint
import dev.nightjar.mast.core.api.read.PlaceSummary
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.RangeDay
import dev.nightjar.mast.core.api.read.SignalBaseline
import dev.nightjar.mast.core.api.read.SignalMetric
import dev.nightjar.mast.core.api.read.UnavailableReason
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.LocalDate
import nightjar.contract.v1.NetType

/**
 * The seed data of the screen read fakes. The numbers are made up: positions are in open sea, cell
 * keys use the test network, and no value belongs to a real person or place.
 */
object ReadModelSeed {
    private const val HOURS_PER_DAY: Int = 24
    private const val DAYS_IN_RANGE: Long = 30
    private const val HOUR_MS: Long = 3_600_000L
    private const val METRES_PER_DEGREE: Double = 111_320.0

    fun appliedRows(): List<AppliedRow> {
        val since = DesignSeed.at(DesignSeed.TODAY, 14, 3)
        return listOf(
            AppliedRow(
                featureId = "block-2g",
                sim = DesignSeed.SIM_1,
                state = AppliedState.APPLIED,
                sinceMs = since,
                readbackMs = since + 1_000L,
                txnId = DesignSeed.BLOCK_2G_TXN,
            ),
            AppliedRow(
                featureId = "require-encryption",
                state = AppliedState.APPLIED,
                sinceMs = since - 3 * HOUR_MS,
                readbackMs = since - 3 * HOUR_MS + 1_000L,
            ),
            AppliedRow(
                featureId = "fake-cell-barring",
                state = AppliedState.HELD,
                sinceMs = since - 3 * HOUR_MS,
                heldReason = HeldReason.NEEDS_MODEM_RESTART,
            ),
            AppliedRow(
                featureId = "telemetry-firewall",
                state = AppliedState.PAUSED,
                sinceMs = since - 5 * HOUR_MS,
                readbackMs = since - 5 * HOUR_MS + 1_000L,
            ),
        )
    }

    fun allowedNow(): AllowedNow = AllowedNow(
        rows = listOf(DesignSeed.SIM_1, DesignSeed.SIM_2).map { sim ->
            AllowedRow(
                sim = sim,
                generations = mapOf(
                    RadioGeneration.G5 to AllowState.ALLOWED,
                    RadioGeneration.G4 to AllowState.ALLOWED,
                    RadioGeneration.G3 to AllowState.ALLOWED,
                    RadioGeneration.G2 to AllowState.BLOCKED,
                ),
                requireEncryption = true,
                wifiCalling = WifiCallingMode.FAMILIAR_ONLY,
            )
        },
        avoidedCells = 1,
        checkedMs = DesignSeed.at(DesignSeed.TODAY, 14, 2),
    )

    fun changeLog(): List<ChangeEntry> {
        val at = DesignSeed.at(DesignSeed.TODAY, 14, 3)
        return listOf(
            ChangeEntry(
                atMs = at,
                featureId = "block-2g",
                sim = DesignSeed.SIM_1,
                fromValue = "off",
                toValue = "on",
                source = ChangeSource.ATTACK,
                outcome = ChangeOutcome.READ_BACK,
                readbackMs = at + 1_000L,
                txnId = DesignSeed.BLOCK_2G_TXN,
            ),
            ChangeEntry(
                atMs = at - 3 * HOUR_MS,
                featureId = "fake-cell-barring",
                fromValue = "off",
                toValue = "on",
                source = ChangeSource.LEVEL,
                sourceDetail = "Prevent",
                outcome = ChangeOutcome.HELD,
                heldReason = HeldReason.NEEDS_MODEM_RESTART,
            ),
            ChangeEntry(
                atMs = at - 4 * HOUR_MS,
                featureId = "level",
                sim = DesignSeed.SIM_1,
                fromValue = "watch",
                toValue = "guard",
                source = ChangeSource.YOU,
                outcome = ChangeOutcome.READ_BACK,
                readbackMs = at - 4 * HOUR_MS + 1_000L,
            ),
            ChangeEntry(
                atMs = at - 6 * HOUR_MS,
                featureId = "telemetry-firewall",
                fromValue = "on",
                toValue = "off",
                source = ChangeSource.RULE,
                sourceDetail = "left Office",
                outcome = ChangeOutcome.FAILED,
                failureReason = "readback-mismatch",
            ),
        )
    }

    fun rangeDays(): List<RangeDay> {
        val first = DesignSeed.TODAY.minusDays(DAYS_IN_RANGE - 1)
        return (0L until DAYS_IN_RANGE).mapNotNull { offset ->
            val day = first.plusDays(offset)
            when {
                offset < 2 -> null
                day == DesignSeed.TODAY -> RangeDay(
                    day = day,
                    monitored = true,
                    verdict = Verdict.LIKELY_ATTACK,
                    incidentCount = 1,
                    changeCount = 2,
                    newCells = 1,
                    timeOnNetwork = times(nr = 20 * HOUR_MS, lte = 3 * HOUR_MS, gsm = 3 * 60_000L),
                )
                offset % 7 == 3L -> RangeDay(
                    day = day,
                    monitored = true,
                    verdict = Verdict.WORTH_A_LOOK,
                    incidentCount = 1,
                    newCells = 1,
                    timeOnNetwork = times(nr = 18 * HOUR_MS, lte = 6 * HOUR_MS, gsm = 0L),
                )
                else -> RangeDay(
                    day = day,
                    monitored = true,
                    timeOnNetwork = times(nr = 20 * HOUR_MS, lte = 4 * HOUR_MS, gsm = 0L),
                )
            }
        }
    }

    private fun times(nr: Long, lte: Long, gsm: Long): List<NetTypeTime> = listOfNotNull(
        NetTypeTime(NetType.NET_TYPE_NR_NSA, nr),
        NetTypeTime(NetType.NET_TYPE_LTE, lte),
        if (gsm > 0) NetTypeTime(NetType.NET_TYPE_GSM, gsm) else null,
    )

    fun pathPoints(): Map<SimSlot?, List<PathPoint>> {
        val start = DesignSeed.at(DesignSeed.TODAY, 8, 0)
        val walk = (0 until PATH_LENGTH).map { index ->
            PathPoint(
                atMs = start + index * 10 * DesignSeed.MINUTE_MS,
                lat = 0.0040 + index * 0.0004,
                lon = 0.0020 + index * 0.0003,
                netType = if (index < PATH_LENGTH - 2) NetType.NET_TYPE_NR_NSA else NetType.NET_TYPE_LTE,
                encrypted = true,
                cellKey = if (index == 0) DesignSeed.HOME_CELL else null,
            )
        }
        return mapOf(null to walk, DesignSeed.SIM_1 to walk)
    }

    fun hexCells(): List<HexCell> = listOf(
        hexCell(1L, 0.0040, 0.0020, times(nr = 40 * HOUR_MS, lte = 10 * HOUR_MS, gsm = 0L)),
        hexCell(2L, 0.0094, 0.0020, times(nr = 8 * HOUR_MS, lte = 20 * HOUR_MS, gsm = 0L)),
        hexCell(3L, 0.0067, 0.0067, times(nr = 0L, lte = 2 * HOUR_MS, gsm = 5 * 60_000L)),
    )

    /** A cell with six corners from flat-earth maths around the centre. The seed only needs a shape. */
    fun hexCell(gridIndex: Long, lat: Double, lon: Double, times: List<NetTypeTime>): HexCell {
        val edgeDeg = MapPathLimits.HEX_EDGE_METRES / METRES_PER_DEGREE
        val corners = (0 until 6).map { i ->
            val angle = Math.toRadians(60.0 * i - 30.0)
            MapPosition(lat + edgeDeg * Math.sin(angle), lon + edgeDeg * Math.cos(angle))
        }
        return HexCell(gridIndex, MapPosition(lat, lon), corners, times)
    }

    fun places(): List<PlaceSummary> = listOf(
        PlaceSummary("home", "Home", lat = 0.0040, lon = 0.0020, radiusM = 150, level = Level.GUARD),
        PlaceSummary("office", "Office", lat = 0.0100, lon = 0.0100, radiusM = 200),
    )

    fun identityBaseline(): IdentityRateBaseline {
        val end = DesignSeed.at(DesignSeed.TODAY, 14, 0)
        return IdentityRateBaseline(
            sim = DesignSeed.SIM_1,
            normal = (0 until HOURS_PER_DAY).map { HourBand(it, NormalBand(0.0, 4.0)) },
            observed = (0 until HOURS_PER_DAY).map { HourCount(end - (HOURS_PER_DAY - it) * HOUR_MS, it % 4) },
            learningDays = 9,
            learning = false,
        )
    }

    fun signalBaseline(): SignalBaseline = SignalBaseline(
        cellKey = DesignSeed.HOME_CELL,
        sim = DesignSeed.SIM_1,
        bands = mapOf(
            SignalMetric.RSRP to NormalBand(-105.0, -85.0),
            SignalMetric.RSRQ to NormalBand(-14.0, -8.0),
            SignalMetric.SINR to NormalBand(3.0, 20.0),
        ),
        sampleCount = 1_200,
    )

    fun identityCheck(): CheckDetail = CheckDetail(
        kind = CheckKind.IDENTITY_REQUESTS,
        state = CheckState.CLEAR,
        detectors = listOf(
            DetectorRow("identity-request-rate", DetectorSource.MODEM_LOGS, DetectorState.RUNNING),
            DetectorRow("identity-before-auth", DetectorSource.MODEM_LOGS, DetectorState.RUNNING),
            DetectorRow("identity-android-radio", DetectorSource.ANDROID_RADIO, DetectorState.RUNNING),
            DetectorRow("identity-security-events", DetectorSource.SECURITY_EVENTS, DetectorState.RUNNING),
            DetectorRow(
                "identity-plaintext-nas",
                DetectorSource.MODEM_LOGS,
                DetectorState.NOT_AVAILABLE,
                UnavailableReason.NEEDS_PLAINTEXT_MODEM_LOGS,
            ),
            DetectorRow(
                "identity-framework-hook",
                DetectorSource.FRAMEWORK,
                DetectorState.NOT_AVAILABLE,
                UnavailableReason.NEEDS_LSPOSED,
            ),
        ),
        relatedFeatureIds = listOf("require-encryption"),
    )

    private const val PATH_LENGTH: Int = 8

    /** The first day of the 30-day range that ends on the seeded today. */
    val rangeStart: LocalDate
        get() = DesignSeed.TODAY.minusDays(DAYS_IN_RANGE - 1)
}
