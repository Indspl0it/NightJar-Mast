package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.CheckSummary
import dev.nightjar.mast.core.api.read.ComponentCarrier
import dev.nightjar.mast.core.api.read.DayCount
import dev.nightjar.mast.core.api.read.EventMark
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.read.MapTower
import dev.nightjar.mast.core.api.read.ModemRestart
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.NeighbourCell
import dev.nightjar.mast.core.api.read.NetSegment
import dev.nightjar.mast.core.api.read.NetTypeTime
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.ShieldState
import dev.nightjar.mast.core.api.read.SimServices
import dev.nightjar.mast.core.api.read.SimStatus
import dev.nightjar.mast.core.api.read.SimTrack
import dev.nightjar.mast.core.api.read.SourceHealth
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineEvent
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerRef
import dev.nightjar.mast.core.api.read.TowerUse
import dev.nightjar.mast.core.api.read.TowerVisit
import dev.nightjar.mast.core.api.read.TrustCheck
import dev.nightjar.mast.core.api.read.TrustCheckKind
import dev.nightjar.mast.core.api.read.WeekCounts
import dev.nightjar.mast.core.api.read.WeekDay
import dev.nightjar.mast.core.api.read.WeekSummary
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType

/**
 * The synthetic data of the design mockup screens, for the read fakes and the screen previews.
 *
 * The scenario of the data: on Saturday 21 November 2026 a tower that the phone never used pushed
 * SIM 1 from 5G to 2G at 14:02 and turned encryption off for 3 minutes. The app blocked 2G at
 * 14:05 and SIM 1 went back to encrypted 5G. Earlier that day, at 11:40, SIM 2 received a burst of
 * 14 pages in 15 minutes, 6 times the usual rate. The modem was not visible for one minute on
 * Friday at 22:15, when it restarted.
 *
 * All times are UTC, and the fakes use [ZONE] as the device time zone. The data is synthetic: the
 * test network `001-01`, made-up cell numbers, made-up place names, positions near 0 N 0 E, and
 * the example hosts of RFC 2606. No value comes from a real subscriber, phone, cell or place.
 *
 * Each function returns new objects, so callers can change their copies freely.
 */
public object DesignSeed {
    /** The device time zone of the seed data. */
    public val ZONE: ZoneId = ZoneOffset.UTC

    /** One minute, in milliseconds. */
    public const val MINUTE_MS: Long = 60_000L

    /** The attack: 2026-11-21 14:02 UTC. */
    public const val ATTACK_MS: Long = 1_795_269_720_000L

    /** The start of the paging burst on SIM 2: 142 minutes before the attack, at 11:40. */
    public const val PAGING_SPIKE_MS: Long = ATTACK_MS - 142 * MINUTE_MS

    /** "Now" in the seed data: 14:10, after the app blocked 2G. */
    public const val NOW_MS: Long = ATTACK_MS + 8 * MINUTE_MS

    /** The test network country code. */
    public const val TEST_MCC: String = "001"

    /** The test network code. */
    public const val TEST_MNC: String = "01"

    /** The carrier name of SIM 1. */
    public const val CARRIER_1: String = "Test Net A"

    /** The carrier name of SIM 2. */
    public const val CARRIER_2: String = "Test Net B"

    /** The tower at home, used by SIM 1. */
    public const val HOME_CELL: String = "nr:001-01:4101:12289"

    /** The tower at the office, used by SIM 1. */
    public const val OFFICE_CELL: String = "nr:001-01:4102:12290"

    /** The new 2G tower of the attack. */
    public const val ATTACK_CELL: String = "gsm:001-01:8011:52113"

    /** The tower at home, used by SIM 2. */
    public const val HOME_CELL_2: String = "nr:001-01:4201:22529"

    /** The 4G tower that SIM 2 used in the morning. */
    public const val MORNING_CELL_2: String = "lte:001-01:4202:22530"

    /** The tower at the office, used by SIM 2. */
    public const val OFFICE_CELL_2: String = "nr:001-01:4203:22531"

    /** The unknown tower near the office on Tuesday 17 November. */
    public const val TUESDAY_CELL: String = "lte:001-01:4301:33025"

    /** The unknown tower on Sunday 8 November. */
    public const val EARLIER_CELL: String = "lte:001-01:4302:33026"

    /** The day of the attack, a Saturday. */
    public val TODAY: LocalDate = LocalDate.of(2026, 11, 21)

    /** The first day of the week screen: Sunday 15 November. */
    public val WEEK_START: LocalDate = LocalDate.of(2026, 11, 15)

    /** The first day of the week before, and of the 14-day strip on the timeline screen. */
    public val PREVIOUS_WEEK_START: LocalDate = LocalDate.of(2026, 11, 8)

    /** The first day of the 14-day strip on the timeline screen. */
    public val STRIP_START: LocalDate = PREVIOUS_WEEK_START

    /** The day of the unknown tower near the office. */
    public val TUESDAY: LocalDate = LocalDate.of(2026, 11, 17)

    /** The day with the modem restart: Friday 20 November. */
    public val RESTART_DAY: LocalDate = LocalDate.of(2026, 11, 20)

    /** The screens call this SIM "SIM 1". */
    public val SIM_1: SimSlot = SimSlot(0)

    /** The screens call this SIM "SIM 2". */
    public val SIM_2: SimSlot = SimSlot(1)

    /** The incident of the attack. */
    public val ATTACK_INCIDENT: IncidentId = IncidentId(1)

    /** The incident of the paging burst. */
    public val PAGING_INCIDENT: IncidentId = IncidentId(2)

    /** The unknown tower incident on Tuesday 17 November. */
    public val TUESDAY_INCIDENT: IncidentId = IncidentId(3)

    /** The unknown tower incident on Sunday 8 November, in the week before. */
    public val EARLIER_INCIDENT: IncidentId = IncidentId(4)

    /** The journal transaction that blocked 2G on SIM 1 at 14:05. */
    public val BLOCK_2G_TXN: TxnId = TxnId(1)

    /** The time when monitoring started: 1 November 2026 00:00 UTC. */
    public val MONITORED_SINCE_MS: Long = at(LocalDate.of(2026, 11, 1), 0, 0)

    // The phone booted on 19 November at 00:00. Elapsed times count from then.
    private val BOOT_MS: Long = at(LocalDate.of(2026, 11, 19), 0, 0)

    private const val HOURS_PER_DAY: Int = 24
    private const val NANOS_PER_MILLI: Int = 1_000_000
    private const val DAYS_PER_WEEK: Long = 7
    private const val UINT32_MASK: Long = 0xFFFF_FFFFL

    /**
     * Returns the UTC epoch milliseconds of [hour]:[minute]:[second].[milli] on [day] in [ZONE].
     * Hour 24 with minute 0 means the start of the next day.
     */
    public fun at(day: LocalDate, hour: Int, minute: Int, second: Int = 0, milli: Int = 0): Long {
        if (hour == HOURS_PER_DAY) {
            require(minute == 0 && second == 0 && milli == 0) { "Hour 24 is only valid as 24:00." }
            return day.plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli()
        }
        return day.atTime(hour, minute, second, milli * NANOS_PER_MILLI)
            .atZone(ZONE)
            .toInstant()
            .toEpochMilli()
    }

    /** The span from [startH]:[startM] to [endH]:[endM] on [day]. */
    public fun span(day: LocalDate, startH: Int, startM: Int, endH: Int, endM: Int): TimeSpan =
        TimeSpan(at(day, startH, startM), at(day, endH, endM))

    /** The spans when the app could not see the modem: one minute on Friday at 22:15. */
    public fun blindSpans(): List<TimeSpan> = listOf(span(RESTART_DAY, 22, 15, 22, 16))

    /** Returns the contract cell key of a canonical text [key]. */
    public fun cell(key: String): CellKey =
        requireNotNull(CellKeys.toProto(key)) { "Not a canonical cell key: $key" }

    /** Returns the day of [epochMs] in [ZONE]. */
    public fun dayOf(epochMs: Long): LocalDate = Instant.ofEpochMilli(epochMs).atZone(ZONE).toLocalDate()

    // Towers.

    /**
     * Returns the tower reference of a seed tower.
     *
     * @throws IllegalArgumentException when [cellKey] is not a seed tower.
     */
    public fun towerRef(cellKey: String): TowerRef = when (cellKey) {
        HOME_CELL, HOME_CELL_2 -> TowerRef(
            cellKey = cellKey,
            netType = NetType.NET_TYPE_NR_NSA,
            placeName = "Home",
            localityName = "Hill Road",
            state = TowerState.KNOWN,
        )
        OFFICE_CELL, OFFICE_CELL_2 -> TowerRef(
            cellKey = cellKey,
            netType = NetType.NET_TYPE_NR_NSA,
            placeName = "Office",
            localityName = "Tech Park",
            state = TowerState.KNOWN,
        )
        ATTACK_CELL -> TowerRef(
            cellKey = cellKey,
            netType = NetType.NET_TYPE_GSM,
            localityName = "Station Road",
            state = TowerState.UNTRUSTED,
        )
        MORNING_CELL_2 -> TowerRef(
            cellKey = cellKey,
            netType = NetType.NET_TYPE_LTE,
            localityName = "Lake View",
            state = TowerState.KNOWN,
        )
        TUESDAY_CELL -> TowerRef(
            cellKey = cellKey,
            netType = NetType.NET_TYPE_LTE,
            localityName = "Tech Park",
            state = TowerState.NEW,
        )
        EARLIER_CELL -> TowerRef(
            cellKey = cellKey,
            netType = NetType.NET_TYPE_LTE,
            localityName = "Lake View",
            state = TowerState.NEW,
        )
        else -> throw IllegalArgumentException("Not a seed tower: $cellKey")
    }

    /** All seed towers, each as its map entry and its tower screen detail. */
    public fun towers(): List<Pair<MapTower, TowerDetail>> = listOf(
        seedTower(
            cellKey = HOME_CELL,
            position = 0.0010 to 0.0010,
            rangeM = 600,
            firstSeenMs = MONITORED_SINCE_MS,
            uses = listOf(
                TowerUse(SIM_1, span(TODAY, 0, 0, 8, 10), NetType.NET_TYPE_NR_NSA),
                TowerUse(SIM_1, TimeSpan(at(TODAY, 14, 5), NOW_MS), NetType.NET_TYPE_NR_NSA),
            ),
        ),
        seedTower(
            cellKey = OFFICE_CELL,
            position = 0.0300 to 0.0200,
            rangeM = 500,
            firstSeenMs = MONITORED_SINCE_MS,
            uses = listOf(TowerUse(SIM_1, span(TODAY, 8, 10, 14, 1), NetType.NET_TYPE_NR_NSA)),
        ),
        seedTower(
            cellKey = HOME_CELL_2,
            position = 0.0012 to 0.0008,
            rangeM = 700,
            firstSeenMs = MONITORED_SINCE_MS,
            uses = listOf(TowerUse(SIM_2, span(TODAY, 0, 0, 6, 0), NetType.NET_TYPE_NR_NSA)),
        ),
        seedTower(
            cellKey = MORNING_CELL_2,
            position = 0.0050 to 0.0040,
            rangeM = 1_500,
            firstSeenMs = MONITORED_SINCE_MS,
            uses = listOf(TowerUse(SIM_2, span(TODAY, 6, 0, 8, 10), NetType.NET_TYPE_LTE)),
        ),
        seedTower(
            cellKey = OFFICE_CELL_2,
            position = 0.0302 to 0.0198,
            rangeM = 500,
            firstSeenMs = MONITORED_SINCE_MS,
            uses = listOf(TowerUse(SIM_2, TimeSpan(at(TODAY, 8, 10), NOW_MS), NetType.NET_TYPE_NR_NSA)),
        ),
        attackTower(),
        seedTower(
            cellKey = TUESDAY_CELL,
            position = 0.0320 to 0.0230,
            rangeM = 900,
            firstSeenMs = at(TUESDAY, 16, 20),
            uses = listOf(TowerUse(SIM_1, span(TUESDAY, 16, 20, 16, 34), NetType.NET_TYPE_LTE)),
            incidents = listOf(TUESDAY_INCIDENT),
        ),
        seedTower(
            cellKey = EARLIER_CELL,
            position = 0.0055 to 0.0045,
            rangeM = 1_200,
            firstSeenMs = at(PREVIOUS_WEEK_START, 9, 30),
            uses = listOf(TowerUse(SIM_2, span(PREVIOUS_WEEK_START, 9, 30, 9, 41), NetType.NET_TYPE_LTE)),
            incidents = listOf(EARLIER_INCIDENT),
        ),
    )

    // The tower screen: 4 of 5 checks failed. The signal timing says 2 km, the tower claims 300 m.
    private fun attackTower(): Pair<MapTower, TowerDetail> {
        val ref = towerRef(ATTACK_CELL)
        val map = MapTower(ref, lat = 0.0040, lon = 0.0020, rangeM = 300, linkedToIncident = true)
        val record = TowerRecord(
            radio = NetType.NET_TYPE_GSM,
            mcc = 1,
            mnc = 1,
            area = 8011,
            cid = 52113,
            lat = 0.0040,
            lon = 0.0020,
            rangeM = 300,
            samples = 1,
            firstSeenMs = at(TODAY, 14, 1),
            lastSeenMs = at(TODAY, 14, 5),
            trust = "untrusted",
        )
        val detail = TowerDetail(
            tower = ref,
            record = record,
            checks = listOf(
                TrustCheck(TrustCheckKind.SEEN_BEFORE, CheckResult.FAIL),
                TrustCheck(TrustCheckKind.DISTANCE, CheckResult.FAIL),
                TrustCheck(TrustCheckKind.BAND, CheckResult.PASS),
                TrustCheck(TrustCheckKind.NEIGHBOURS, CheckResult.FAIL),
                TrustCheck(TrustCheckKind.ENCRYPTION, CheckResult.FAIL),
            ),
            linkedIncidents = listOf(ATTACK_INCIDENT),
            uses = listOf(
                TowerUse(SIM_1, span(TODAY, 14, 1, 14, 2), NetType.NET_TYPE_LTE),
                TowerUse(SIM_1, span(TODAY, 14, 2, 14, 5), NetType.NET_TYPE_GSM),
            ),
            measuredDistanceM = 2_000,
            claimedDistanceM = 300,
        )
        return map to detail
    }

    /** The text that the store keeps in the trust column of a seed tower with [state]. */
    private fun storedTrustOf(state: TowerState?): String = when (state) {
        TowerState.KNOWN -> "trusted"
        TowerState.NEW -> "new"
        TowerState.SUSPECT -> "suspect"
        TowerState.UNTRUSTED -> "untrusted"
        null -> "unknown"
    }

    private fun seedTower(
        cellKey: String,
        position: Pair<Double, Double>,
        rangeM: Int,
        firstSeenMs: Long,
        uses: List<TowerUse>,
        incidents: List<IncidentId> = emptyList(),
    ): Pair<MapTower, TowerDetail> {
        val ref = towerRef(cellKey)
        val proto = cell(cellKey)
        val (lat, lon) = position
        val record = TowerRecord(
            radio = ref.netType,
            mcc = proto.mcc.toInt(),
            mnc = proto.mnc.toInt(),
            area = proto.tac_or_lac.toLong() and UINT32_MASK,
            cid = proto.cell_id,
            lat = lat,
            lon = lon,
            rangeM = rangeM,
            samples = 40,
            firstSeenMs = firstSeenMs,
            lastSeenMs = uses.maxOfOrNull { it.span.endMs } ?: firstSeenMs,
            trust = storedTrustOf(ref.state),
        )
        // 5G does not report the signal timing, so the distance check needs 4G or 2G.
        val distance = if (ref.netType == NetType.NET_TYPE_LTE) CheckResult.PASS else CheckResult.NOT_CHECKED
        val seenBefore = if (ref.state == TowerState.KNOWN) CheckResult.PASS else CheckResult.FAIL
        val detail = TowerDetail(
            tower = ref,
            record = record,
            checks = listOf(
                TrustCheck(TrustCheckKind.SEEN_BEFORE, seenBefore),
                TrustCheck(TrustCheckKind.DISTANCE, distance),
                TrustCheck(TrustCheckKind.BAND, CheckResult.PASS),
                TrustCheck(TrustCheckKind.NEIGHBOURS, CheckResult.PASS),
                TrustCheck(TrustCheckKind.ENCRYPTION, CheckResult.PASS),
            ),
            linkedIncidents = incidents,
            uses = uses,
        )
        val map = MapTower(
            tower = ref,
            lat = lat,
            lon = lon,
            rangeM = rangeM,
            linkedToIncident = incidents.isNotEmpty(),
        )
        return map to detail
    }

    // Incidents.

    /** The four incidents of the seed, newest first. */
    public fun incidents(): List<Incident> =
        listOf(attackIncident(), pagingIncident(), tuesdayIncident(), earlierIncident())

    /**
     * The attack: SIM 1 was pushed to 2G with encryption off at 14:02. The app blocked 2G at 14:05.
     * Four findings: the drop to 2G and encryption off (strong), the SIM identity request
     * (medium), and the tower that is new to the phone (weak).
     */
    public fun attackIncident(): Incident {
        val cell = cell(ATTACK_CELL)
        val findings = listOf(
            finding(
                analyzerId = "network_downgrade",
                signalClass = SignalClass.STRONG,
                severity = RawSeverity.HIGH,
                type = IncidentType.FORCED_2G,
                tsMs = ATTACK_MS,
                confidence = Confidence.CONFIDENCE_HIGH,
                cell = cell,
                sim = SIM_1,
                evidence = listOf(101L, 102L),
            ),
            finding(
                analyzerId = "new_tower",
                signalClass = SignalClass.WEAK,
                severity = RawSeverity.INFO,
                type = IncidentType.FORCED_2G,
                tsMs = ATTACK_MS,
                confidence = Confidence.CONFIDENCE_MEDIUM,
                cell = cell,
                sim = SIM_1,
                evidence = listOf(101L),
            ),
            finding(
                analyzerId = "identity_request",
                signalClass = SignalClass.MEDIUM,
                severity = RawSeverity.LOW,
                type = IncidentType.FORCED_2G,
                tsMs = at(TODAY, 14, 2, 3, 517),
                confidence = Confidence.CONFIDENCE_MEDIUM,
                cell = cell,
                sim = SIM_1,
                evidence = listOf(103L),
            ),
            finding(
                analyzerId = "encryption_off",
                signalClass = SignalClass.STRONG,
                severity = RawSeverity.HIGH,
                type = IncidentType.FORCED_2G,
                tsMs = at(TODAY, 14, 2, 5, 640),
                confidence = Confidence.CONFIDENCE_HIGH,
                cell = cell,
                sim = SIM_1,
                evidence = listOf(105L),
            ),
        )
        return incident(
            id = ATTACK_INCIDENT,
            type = IncidentType.FORCED_2G,
            verdict = Verdict.LIKELY_ATTACK,
            sim = SIM_1,
            cells = listOf(cell),
            findings = findings,
            actions = listOf(BLOCK_2G_TXN),
        )
    }

    /** The paging burst on SIM 2 at 11:40: 14 pages in 15 minutes, and no call or SMS after them. */
    public fun pagingIncident(): Incident {
        val cell = cell(OFFICE_CELL_2)
        val findings = listOf(
            finding(
                analyzerId = "paging_rate",
                signalClass = SignalClass.MEDIUM,
                severity = RawSeverity.LOW,
                type = IncidentType.LOCATION_REQUESTED,
                tsMs = PAGING_SPIKE_MS,
                confidence = Confidence.CONFIDENCE_MEDIUM,
                cell = cell,
                sim = SIM_2,
                evidence = listOf(201L, 202L, 203L),
                rateBased = true,
            ),
            finding(
                analyzerId = "paging_without_service",
                signalClass = SignalClass.MEDIUM,
                severity = RawSeverity.LOW,
                type = IncidentType.LOCATION_REQUESTED,
                tsMs = PAGING_SPIKE_MS + 15 * MINUTE_MS,
                confidence = Confidence.CONFIDENCE_MEDIUM,
                cell = cell,
                sim = SIM_2,
                evidence = listOf(204L),
                rateBased = true,
            ),
        )
        return incident(
            id = PAGING_INCIDENT,
            type = IncidentType.LOCATION_REQUESTED,
            verdict = Verdict.WORTH_A_LOOK,
            sim = SIM_2,
            cells = listOf(cell),
            findings = findings,
            actions = emptyList(),
        )
    }

    /** An unknown tower near the office on Tuesday 17 November at 16:20. */
    public fun tuesdayIncident(): Incident = unknownTowerIncident(
        id = TUESDAY_INCIDENT,
        cellKey = TUESDAY_CELL,
        sim = SIM_1,
        tsMs = at(TUESDAY, 16, 20),
        evidence = 301L,
    )

    /** An unknown tower on Sunday 8 November at 09:30, in the week before. */
    public fun earlierIncident(): Incident = unknownTowerIncident(
        id = EARLIER_INCIDENT,
        cellKey = EARLIER_CELL,
        sim = SIM_2,
        tsMs = at(PREVIOUS_WEEK_START, 9, 30),
        evidence = 401L,
    )

    private fun unknownTowerIncident(
        id: IncidentId,
        cellKey: String,
        sim: SimSlot,
        tsMs: Long,
        evidence: Long,
    ): Incident {
        val cell = cell(cellKey)
        val finding = finding(
            analyzerId = "unknown_tower",
            signalClass = SignalClass.MEDIUM,
            severity = RawSeverity.LOW,
            type = IncidentType.UNTRUSTED_TOWER,
            tsMs = tsMs,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            cell = cell,
            sim = sim,
            evidence = listOf(evidence),
        )
        return incident(
            id = id,
            type = IncidentType.UNTRUSTED_TOWER,
            verdict = Verdict.WORTH_A_LOOK,
            sim = sim,
            cells = listOf(cell),
            findings = listOf(finding),
            actions = emptyList(),
            reviewed = true,
        )
    }

    /**
     * The live changes of the attack incident, in order: opened as "suspicious" at the drop to
     * 2G, raised to "threat" when encryption went off, closed after the block.
     */
    public fun attackUpdates(): List<IncidentUpdate> {
        val closed = attackIncident()
        val opened = closed.copy(
            verdict = Verdict.WORTH_A_LOOK,
            verdictBeforeGates = Verdict.WORTH_A_LOOK,
            open = true,
            foldCount = 1,
            signals = closed.signals.take(1),
            actionsTaken = emptyList(),
            endNs = closed.startNs,
            endEpochMs = closed.startEpochMs,
        )
        val raised = closed.copy(open = true, actionsTaken = emptyList())
        return listOf(
            IncidentUpdate(opened, IncidentChange.OPENED),
            IncidentUpdate(raised, IncidentChange.UPDATED, previousVerdict = Verdict.WORTH_A_LOOK),
            IncidentUpdate(closed, IncidentChange.CLOSED, previousVerdict = Verdict.LIKELY_ATTACK),
        )
    }

    private fun incident(
        id: IncidentId,
        type: IncidentType,
        verdict: Verdict,
        sim: SimSlot,
        cells: List<CellKey>,
        findings: List<Finding>,
        actions: List<TxnId>,
        reviewed: Boolean = false,
    ): Incident {
        val start = findings.minOf { it.tsEpochMs }
        val end = findings.maxOf { it.tsEpochMs }
        return Incident(
            id = id,
            type = type,
            verdict = verdict,
            verdictBeforeGates = verdict,
            sims = setOf(sim),
            cells = cells,
            startNs = elapsedNs(start),
            endNs = elapsedNs(end),
            startEpochMs = start,
            endEpochMs = end,
            open = false,
            foldCount = findings.size,
            signals = findings,
            gatesApplied = emptySet(),
            actionsTaken = actions,
            userVerdict = UserVerdict.NONE,
            reviewed = reviewed,
        )
    }

    private fun finding(
        analyzerId: String,
        signalClass: SignalClass,
        severity: RawSeverity,
        type: IncidentType,
        tsMs: Long,
        confidence: Confidence,
        cell: CellKey,
        sim: SimSlot,
        evidence: List<Long>,
        rateBased: Boolean = false,
    ): Finding = Finding(
        analyzerId = analyzerId,
        analyzerVersion = 1,
        sim = sim,
        rawSeverity = severity,
        signalClass = signalClass,
        incidentType = type,
        reason = "${analyzerId}_reason",
        signalKey = analyzerId,
        phenomenon = analyzerId,
        tags = listOf(analyzerId),
        clusterKey = "cluster_${cell.tac_or_lac}",
        evidenceSeqs = evidence,
        gatesEvaluated = emptyList(),
        rateBased = rateBased,
        confidence = confidence,
        cellKey = cell,
        tsElapsedNs = elapsedNs(tsMs),
        tsEpochMs = tsMs,
    )

    // Elapsed time since boot. An incident from before the boot gets a negative value.
    private fun elapsedNs(epochMs: Long): Long = (epochMs - BOOT_MS) * NANOS_PER_MILLI

    // Status.

    private fun simStatuses(encrypted: Boolean?): List<SimStatus> = listOf(
        SimStatus(
            sim = SIM_1,
            subId = 1,
            carrierName = CARRIER_1,
            netType = NetType.NET_TYPE_NR_NSA,
            encrypted = encrypted,
            inService = true,
        ),
        SimStatus(
            sim = SIM_2,
            subId = 2,
            carrierName = CARRIER_2,
            netType = NetType.NET_TYPE_NR_NSA,
            encrypted = encrypted,
            inService = true,
        ),
    )

    private fun checkRows(state: (CheckKind) -> CheckState): List<CheckSummary> = CheckKind.entries.flatMap { kind ->
        listOf(
            CheckSummary(kind, state(kind), sim = SIM_1),
            CheckSummary(kind, state(kind), sim = SIM_2),
        )
    }

    /**
     * The status screen on the attack day: "Threat". One row for each pair of check and
     * SIM: encryption off for 3 minutes on SIM 1, 5G to 2G at 14:02 on SIM 1, and identity requests
     * normal on both SIMs.
     */
    public fun statusAttack(): StatusSummary {
        val flagged = listOf(
            CheckSummary(
                kind = CheckKind.ENCRYPTION,
                state = CheckState.FLAGGED,
                verdict = Verdict.LIKELY_ATTACK,
                sim = SIM_1,
                incidentId = ATTACK_INCIDENT,
                atMs = ATTACK_MS,
                durationMs = 3 * MINUTE_MS,
            ),
            CheckSummary(
                kind = CheckKind.NETWORK_TYPE,
                state = CheckState.FLAGGED,
                verdict = Verdict.WORTH_A_LOOK,
                sim = SIM_1,
                incidentId = ATTACK_INCIDENT,
                atMs = ATTACK_MS,
                durationMs = 3 * MINUTE_MS,
                fromNetType = NetType.NET_TYPE_NR_NSA,
                toNetType = NetType.NET_TYPE_GSM,
            ),
        )
        val checks = checkRows { CheckState.CLEAR }.map { row ->
            flagged.firstOrNull { it.kind == row.kind && it.sim == row.sim } ?: row
        }
        return StatusSummary(
            verdict = Verdict.LIKELY_ATTACK,
            leadIncident = ATTACK_INCIDENT,
            protectedByAction = true,
            checks = checks,
            sims = simStatuses(encrypted = true),
            monitoring = MonitoringState.LIVE,
            updatedMs = at(TODAY, 14, 5),
        )
    }

    /** The status screen later on the attack day: "Secure". Every check is clear on both SIMs. */
    public fun statusAllClear(): StatusSummary = StatusSummary(
        verdict = null,
        checks = checkRows { CheckState.CLEAR },
        sims = simStatuses(encrypted = true),
        monitoring = MonitoringState.LIVE,
        updatedMs = at(TODAY, 18, 0),
    )

    /**
     * The status screen when a data source is off: no verdict, but the encryption check is not
     * seen on either SIM, so the screen cannot say "Secure".
     */
    public fun statusPartlyBlind(): StatusSummary = StatusSummary(
        verdict = null,
        checks = checkRows { kind -> if (kind == CheckKind.ENCRYPTION) CheckState.NOT_SEEN else CheckState.CLEAR },
        sims = simStatuses(encrypted = null),
        monitoring = MonitoringState.DEGRADED,
        updatedMs = NOW_MS,
    )

    /** The status before the data sources send data: every check is not seen on both SIMs. */
    public fun statusStarting(): StatusSummary = StatusSummary(
        verdict = null,
        checks = checkRows { CheckState.NOT_SEEN },
        sims = listOf(
            SimStatus(SIM_1, netType = null, encrypted = null, inService = false),
            SimStatus(SIM_2, netType = null, encrypted = null, inService = false),
        ),
        monitoring = MonitoringState.STARTING,
        updatedMs = NOW_MS,
    )

    // Network type segments.

    /**
     * The network type segments of one SIM on one day.
     *
     * The days from [STRIP_START] to the day before [TODAY] have the same pattern: 5G, no service
     * on both SIMs from 08:00 to 08:08, then 4G (08:08 to 12:16) and 3G (12:16 to 12:32) on SIM 1,
     * then 5G. The blind minute on [RESTART_DAY] has no segment. On [TODAY], SIM 1 drops to 4G at
     * 14:01 and to 2G from 14:02 to 14:05, and SIM 2 uses 4G from 06:00 to 08:10. [TODAY] stops at
     * [NOW_MS]. Other days and other SIMs have no segments.
     */
    public fun segments(sim: SimSlot, day: LocalDate): List<NetSegment> {
        if (sim != SIM_1 && sim != SIM_2) return emptyList()
        val nr = NetType.NET_TYPE_NR_NSA
        val lte = NetType.NET_TYPE_LTE
        if (day == TODAY) {
            return if (sim == SIM_1) {
                listOf(
                    NetSegment(span(day, 0, 0, 14, 1), nr),
                    NetSegment(span(day, 14, 1, 14, 2), lte),
                    NetSegment(span(day, 14, 2, 14, 5), NetType.NET_TYPE_GSM),
                    NetSegment(TimeSpan(at(day, 14, 5), NOW_MS), nr),
                )
            } else {
                listOf(
                    NetSegment(span(day, 0, 0, 6, 0), nr),
                    NetSegment(span(day, 6, 0, 8, 10), lte),
                    NetSegment(TimeSpan(at(day, 8, 10), NOW_MS), nr),
                )
            }
        }
        if (day.isBefore(STRIP_START) || !day.isBefore(TODAY)) return emptyList()
        val pattern = if (sim == SIM_1) {
            listOf(
                NetSegment(span(day, 0, 0, 8, 0), nr),
                NetSegment(span(day, 8, 0, 8, 8), NetType.NET_TYPE_NONE),
                NetSegment(span(day, 8, 8, 12, 16), lte),
                NetSegment(span(day, 12, 16, 12, 32), NetType.NET_TYPE_UMTS),
                NetSegment(span(day, 12, 32, 24, 0), nr),
            )
        } else {
            listOf(
                NetSegment(span(day, 0, 0, 8, 0), nr),
                NetSegment(span(day, 8, 0, 8, 8), NetType.NET_TYPE_NONE),
                NetSegment(span(day, 8, 8, 24, 0), nr),
            )
        }
        return cutBlind(pattern)
    }

    /**
     * The one phone row of the week screen for [day]: at each moment, the lowest network type of
     * any SIM with service, as [WeekDay] defines it.
     */
    public fun phoneSegments(day: LocalDate): List<NetSegment> {
        if (day != TODAY) {
            // On the other days SIM 1 is never above SIM 2, and both SIMs lose service together,
            // so the phone row is the SIM 1 row.
            return segments(SIM_1, day)
        }
        val nr = NetType.NET_TYPE_NR_NSA
        return listOf(
            NetSegment(span(day, 0, 0, 6, 0), nr),
            NetSegment(span(day, 6, 0, 8, 10), NetType.NET_TYPE_LTE),
            NetSegment(span(day, 8, 10, 14, 1), nr),
            NetSegment(span(day, 14, 1, 14, 2), NetType.NET_TYPE_LTE),
            NetSegment(span(day, 14, 2, 14, 5), NetType.NET_TYPE_GSM),
            NetSegment(TimeSpan(at(day, 14, 5), NOW_MS), nr),
        )
    }

    // Removes the blind spans from the segments. A segment that a blind span cuts becomes two.
    private fun cutBlind(segments: List<NetSegment>): List<NetSegment> {
        val blind = blindSpans()
        return segments.flatMap { segment ->
            var parts = listOf(segment.span)
            for (cut in blind) {
                parts = parts.flatMap { part -> cutOne(part, cut) }
            }
            parts.map { NetSegment(it, segment.netType) }
        }
    }

    private fun cutOne(part: TimeSpan, cut: TimeSpan): List<TimeSpan> {
        if (!part.overlaps(cut)) return listOf(part)
        return listOfNotNull(
            if (cut.startMs > part.startMs) TimeSpan(part.startMs, cut.startMs) else null,
            if (cut.endMs < part.endMs) TimeSpan(cut.endMs, part.endMs) else null,
        )
    }

    // Timeline.

    private fun incidentEvent(incident: Incident): TimelineEvent = TimelineEvent(
        atMs = incident.startEpochMs,
        kind = TimelineEventKind.INCIDENT,
        sim = incident.sims.first(),
        incidentId = incident.id,
        incidentType = incident.type,
        verdict = incident.verdict,
        protectedByAction = incident.actionsTaken.isNotEmpty(),
    )

    private fun towerChange(atMs: Long, sim: SimSlot, cellKey: String): TimelineEvent =
        TimelineEvent(atMs, TimelineEventKind.TOWER_CHANGE, sim, tower = towerRef(cellKey))

    private fun netChange(atMs: Long, sim: SimSlot, from: NetType, to: NetType): TimelineEvent =
        TimelineEvent(atMs, TimelineEventKind.NETWORK_CHANGE, sim, fromNetType = from, toNetType = to)

    /**
     * The timeline of [day]. The seed has data from [STRIP_START] to [TODAY]. Other days have no
     * tracks and no events, and their past part (before [NOW_MS]) is one blind span. Tower visits
     * and tower and network changes are in the seed for [TODAY] only. The other days list their
     * incidents.
     */
    public fun timelineDay(day: LocalDate): TimelineDay {
        if (day.isBefore(STRIP_START) || day.isAfter(TODAY)) {
            // No data: the past part of the day is blind, never quiet.
            return TimelineDay(day, emptyList(), emptyList(), blindSpans = pastAsBlind(daySpan(day, ZONE), NOW_MS))
        }
        val today = day == TODAY
        val events = if (today) todayEvents() else incidentEventsOn(day)
        return TimelineDay(
            day = day,
            tracks = listOf(
                SimTrack(SIM_1, CARRIER_1, segments(SIM_1, day), if (today) todayVisits(SIM_1) else emptyList()),
                SimTrack(SIM_2, CARRIER_2, segments(SIM_2, day), if (today) todayVisits(SIM_2) else emptyList()),
            ),
            events = events,
            blindSpans = clipAndMerge(blindSpans(), daySpan(day, ZONE)),
        )
    }

    private fun incidentEventsOn(day: LocalDate): List<TimelineEvent> = incidents()
        .filter { dayOf(it.startEpochMs) == day }
        .sortedBy { it.startEpochMs }
        .map { incidentEvent(it) }

    private fun todayVisits(sim: SimSlot): List<TowerVisit> = if (sim == SIM_1) {
        listOf(
            TowerVisit(towerRef(HOME_CELL), span(TODAY, 0, 0, 8, 10)),
            TowerVisit(towerRef(OFFICE_CELL), span(TODAY, 8, 10, 14, 1)),
            TowerVisit(towerRef(ATTACK_CELL), span(TODAY, 14, 1, 14, 5)),
            TowerVisit(towerRef(HOME_CELL), TimeSpan(at(TODAY, 14, 5), NOW_MS)),
        )
    } else {
        listOf(
            TowerVisit(towerRef(HOME_CELL_2), span(TODAY, 0, 0, 6, 0)),
            TowerVisit(towerRef(MORNING_CELL_2), span(TODAY, 6, 0, 8, 10)),
            TowerVisit(towerRef(OFFICE_CELL_2), TimeSpan(at(TODAY, 8, 10), NOW_MS)),
        )
    }

    private fun todayEvents(): List<TimelineEvent> {
        val nr = NetType.NET_TYPE_NR_NSA
        val lte = NetType.NET_TYPE_LTE
        val gsm = NetType.NET_TYPE_GSM
        return listOf(
            netChange(at(TODAY, 6, 0), SIM_2, nr, lte),
            towerChange(at(TODAY, 6, 0), SIM_2, MORNING_CELL_2),
            towerChange(at(TODAY, 8, 10), SIM_1, OFFICE_CELL),
            netChange(at(TODAY, 8, 10), SIM_2, lte, nr),
            towerChange(at(TODAY, 8, 10), SIM_2, OFFICE_CELL_2),
            incidentEvent(pagingIncident()),
            towerChange(at(TODAY, 14, 1), SIM_1, ATTACK_CELL),
            netChange(at(TODAY, 14, 1), SIM_1, nr, lte),
            incidentEvent(attackIncident()),
            netChange(at(TODAY, 14, 2), SIM_1, lte, gsm),
            netChange(at(TODAY, 14, 5), SIM_1, gsm, nr),
            towerChange(at(TODAY, 14, 5), SIM_1, HOME_CELL),
        )
    }

    // Week.

    /**
     * The summary of the week that starts on [weekStart].
     *
     * The week of [WEEK_START]: 1 attack blocked, 2 suspicious and 2 new towers, against 0, 1 and
     * 4 in the week before. The time on each network type comes from the phone row: about 81% 5G,
     * 17% 4G, 1% 3G, and 3 minutes of 2G during the attack. The week of [PREVIOUS_WEEK_START] has
     * no week before it in the seed. Any other week is empty, and its past time (before [NOW_MS])
     * counts as blind.
     */
    public fun week(weekStart: LocalDate): WeekSummary {
        val days = (0L until DAYS_PER_WEEK).map { weekStart.plusDays(it) }
        val seeded = weekStart == WEEK_START || weekStart == PREVIOUS_WEEK_START
        val weekIncidents = if (seeded) {
            incidents().filter { dayOf(it.startEpochMs) in days }.sortedBy { it.startEpochMs }
        } else {
            emptyList()
        }
        val weekDays = days.map { day ->
            WeekDay(
                day = day,
                segments = if (seeded) phoneSegments(day) else emptyList(),
                marks = weekIncidents
                    .filter { dayOf(it.startEpochMs) == day }
                    .map { EventMark(it.startEpochMs, it.verdict) },
            )
        }
        val times = LinkedHashMap<NetType, Long>()
        weekDays.flatMap { it.segments }.forEach { segment ->
            times[segment.netType] = saturatingAdd(times[segment.netType] ?: 0L, segment.span.durationMs)
        }
        val counts = when (weekStart) {
            WEEK_START -> WeekCounts(attacksBlocked = 1, worthALook = 2, newTowers = 2)
            PREVIOUS_WEEK_START -> WeekCounts(attacksBlocked = 0, worthALook = 1, newTowers = 4)
            else -> WeekCounts(attacksBlocked = 0, worthALook = 0, newTowers = 0)
        }
        val previous = if (weekStart == WEEK_START) week(PREVIOUS_WEEK_START).counts else null
        val window = daysSpan(days.first(), days.last(), ZONE)
        // A week with no data is blind for all of its past time, never quiet.
        val blind = if (seeded) clipAndMerge(blindSpans(), window) else pastAsBlind(window, NOW_MS)
        return WeekSummary(
            weekStart = weekStart,
            days = weekDays,
            counts = counts,
            previousCounts = previous,
            timeOnNetwork = times.map { (type, ms) -> NetTypeTime(type, ms) },
            events = weekIncidents.map { incidentEvent(it) },
            blindMs = blind.sumOf { it.durationMs },
        )
    }

    // Radio.

    /**
     * The live radio state of [sim] at [NOW_MS]. SIM 1 is on the home tower on 5G at -92 dBm, with
     * a 4G anchor: 120 MHz in total. Other SIMs have no data: no service, and stale.
     *
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE].
     */
    public fun radioLive(sim: SimSlot): RadioLive {
        require(!sim.isDevice) { "Live radio data belongs to one SIM." }
        val serving = signalSamples(sim).lastOrNull()
        return when (sim) {
            SIM_1 -> RadioLive(
                sim = sim,
                subId = 1,
                carrierName = CARRIER_1,
                serving = serving,
                tower = towerRef(HOME_CELL),
                encrypted = true,
                carriers = listOf(
                    ComponentCarrier(NetType.NET_TYPE_LTE, "B3", arfcn = 1650, bandwidthKhz = 20_000, primary = true),
                    ComponentCarrier(NetType.NET_TYPE_NR_NSA, "n78", arfcn = 636_666, bandwidthKhz = 100_000),
                ),
                neighbours = listOf(
                    NeighbourCell(NetType.NET_TYPE_NR_NSA, "n78", arfcn = 636_666, pci = 413, rsrp = -98.0),
                    NeighbourCell(NetType.NET_TYPE_LTE, "B3", arfcn = 1650, pci = 77, rsrp = -101.0),
                    NeighbourCell(NetType.NET_TYPE_LTE, "B40", arfcn = 38_950, pci = 120, rsrp = -106.0),
                    NeighbourCell(NetType.NET_TYPE_LTE, "B1", arfcn = 300, pci = 251, rsrp = -112.0),
                ),
                updatedMs = NOW_MS,
            )
            SIM_2 -> RadioLive(
                sim = sim,
                subId = 2,
                carrierName = CARRIER_2,
                serving = serving,
                tower = towerRef(OFFICE_CELL_2),
                encrypted = true,
                carriers = listOf(
                    ComponentCarrier(
                        netType = NetType.NET_TYPE_LTE,
                        band = "B40",
                        arfcn = 38_950,
                        bandwidthKhz = 20_000,
                        primary = true,
                    ),
                    ComponentCarrier(NetType.NET_TYPE_NR_NSA, "n78", arfcn = 627_264, bandwidthKhz = 100_000),
                ),
                updatedMs = NOW_MS,
            )
            else -> RadioLive(sim = sim, updatedMs = NOW_MS, stale = true)
        }
    }

    /**
     * One serving cell sample each minute for the 60 minutes up to [NOW_MS], oldest first. SIM 1
     * shows the attack: the office tower on 5G, the new tower on 4G at 14:01 and on 2G from 14:02 to
     * 14:05, then the home tower on 5G. SIM 2 stays on 5G. Other SIMs have no samples.
     *
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE].
     */
    public fun signalSamples(sim: SimSlot): List<CellSample> {
        require(!sim.isDevice) { "A cell sample belongs to one SIM." }
        if (sim != SIM_1 && sim != SIM_2) return emptyList()
        return (SAMPLE_MINUTES downTo 0).map { minutesBefore ->
            val ts = NOW_MS - minutesBefore * MINUTE_MS
            if (sim == SIM_2) sim2Sample(ts) else sim1Sample(ts)
        }
    }

    private const val SAMPLE_MINUTES: Int = 60

    private fun sim2Sample(ts: Long): CellSample = CellSample(
        tsMs = ts,
        sim = SIM_2,
        netType = NetType.NET_TYPE_NR_NSA,
        band = "n78",
        arfcn = 627_264,
        pci = 88,
        cellKey = OFFICE_CELL_2,
        tac = 4203,
        rsrp = -95.0,
        rsrq = -12.0,
        sinr = 11.0,
        nrState = "connected",
        screenOn = true,
    )

    private fun sim1Sample(ts: Long): CellSample = when {
        ts < at(TODAY, 14, 1) -> CellSample(
            tsMs = ts,
            sim = SIM_1,
            netType = NetType.NET_TYPE_NR_NSA,
            band = "n78",
            arfcn = 636_666,
            pci = 405,
            cellKey = OFFICE_CELL,
            tac = 4102,
            rsrp = -97.0,
            rsrq = -12.0,
            sinr = 10.0,
            nrState = "connected",
            screenOn = true,
        )
        ts < at(TODAY, 14, 2) -> CellSample(
            tsMs = ts,
            sim = SIM_1,
            netType = NetType.NET_TYPE_LTE,
            band = "B8",
            arfcn = 3_700,
            pci = 3,
            rsrp = -84.0,
            rsrq = -9.0,
            sinr = 15.0,
            ta = 4,
            screenOn = true,
        )
        ts < at(TODAY, 14, 5) -> CellSample(
            tsMs = ts,
            sim = SIM_1,
            netType = NetType.NET_TYPE_GSM,
            band = "GSM900",
            arfcn = 62,
            cellKey = ATTACK_CELL,
            tac = 8011,
            rsrp = -71.0,
            ta = 4,
            screenOn = true,
        )
        else -> CellSample(
            tsMs = ts,
            sim = SIM_1,
            netType = NetType.NET_TYPE_NR_NSA,
            band = "n78",
            arfcn = 636_666,
            pci = 412,
            cellKey = HOME_CELL,
            tac = 4101,
            rsrp = -92.0,
            rsrq = -11.0,
            sinr = 13.0,
            nrState = "connected",
            screenOn = true,
        )
    }

    // Health.

    /**
     * The health screen: monitoring live, one modem restart on Friday at 22:15 at the office (one
     * minute), 1.2% battery each day, no remote SIM changes.
     */
    public fun health(): HealthStatus = HealthStatus(
        monitoring = MonitoringState.LIVE,
        bridge = SourceState.LIVE,
        modemData = SourceState.LIVE,
        sources = listOf(
            SourceHealth("modem_log", SourceState.LIVE, lastDataMs = NOW_MS),
            SourceHealth("modem_requests", SourceState.LIVE, lastDataMs = NOW_MS),
            SourceHealth("telephony", SourceState.LIVE, lastDataMs = NOW_MS),
        ),
        restarts = listOf(ModemRestart(at(RESTART_DAY, 22, 15), durationMs = MINUTE_MS, placeName = "Office")),
        batteryPercentPerDay = 1.2,
        simServices = listOf(
            SimServices(SIM_1, callForwarding = false, simAppsChanged = false, voicemailChanged = false),
            SimServices(SIM_2, callForwarding = false, simAppsChanged = false, voicemailChanged = false),
        ),
        updatedMs = NOW_MS,
    )

    // Protection.

    /** The shields of the protect screen: 5 of 6 on. Block 2G acted once this week. */
    public fun shields(): List<ShieldState> = listOf(
        ShieldState("block_2g", enabled = true, available = true, blockedThisWeek = 1),
        ShieldState("require_encryption", enabled = true, available = true),
        ShieldState("avoid_suspect_cell", enabled = true, available = true),
        ShieldState("silent_sms_alerts", enabled = true, available = true),
        ShieldState("call_forwarding_watchdog", enabled = true, available = true),
        ShieldState("lockdown_on_attack", enabled = false, available = true),
    )

    private fun blockedPerDay(): List<DayCount> = (0L until DAYS_PER_WEEK).map { offset ->
        val day = WEEK_START.plusDays(offset)
        DayCount(day, if (day == TODAY) 1 else 0)
    }

    /**
     * The protect screen: Guard on the device and on both SIMs, 2 places,
     * 3 locked modem settings, 1 protective action this week.
     */
    public fun protection(): ProtectionState {
        val updated = at(TODAY, 14, 5)
        return ProtectionState(
            policies = listOf(
                PolicyState(SimSlot.DEVICE, Level.GUARD, updatedMs = updated),
                PolicyState(SIM_1, Level.GUARD, updatedMs = updated),
                PolicyState(SIM_2, Level.GUARD, updatedMs = updated),
            ),
            shields = shields(),
            blockedPerDay = blockedPerDay(),
            placesCount = 2,
            modemSettingsLocked = 3,
            updatedMs = updated,
        )
    }

    /**
     * The protection state after the user locked down the device for one hour at 14:06. SIM 2
     * keeps its own policy at Watch, but the device lockdown wins: every SIM is at Lockdown.
     */
    public fun protectionDeviceLockdown(): ProtectionState {
        val started = at(TODAY, 14, 6)
        return protection().copy(
            policies = listOf(
                PolicyState(
                    sim = SimSlot.DEVICE,
                    level = Level.GUARD,
                    lockdown = ActiveLockdown.oneHour(started),
                    updatedMs = started,
                ),
                PolicyState(SIM_1, Level.GUARD, updatedMs = started),
                PolicyState(SIM_2, Level.WATCH, updatedMs = started),
            ),
            updatedMs = started,
        )
    }

    // Journal.

    /**
     * The enforcement journal, newest first: 2G blocked on SIM 1 at 14:05 for the attack, a modem
     * setting locked on Monday 16 November, and a change on Thursday 19 November that stopped
     * because an emergency call was active.
     */
    public fun journal(): List<JournalRecord> = listOf(
        JournalRecord(
            txnId = BLOCK_2G_TXN,
            featureId = "block_2g",
            actionId = "disable_2g",
            mechanism = "modem_request",
            target = "network_mode_preference",
            sim = SIM_1,
            prevValue = "ff",
            newValue = "fe",
            readback = "fe",
            state = JournalState.COMMITTED,
            trigger = "incident",
            begunMs = at(TODAY, 14, 5, 31, 105),
            committedMs = at(TODAY, 14, 5, 31, 205),
        ),
        JournalRecord(
            txnId = TxnId(2),
            featureId = "disable_mdt",
            actionId = "disable_mdt",
            mechanism = "modem_setting",
            target = "mdt_reporting",
            prevValue = "01",
            newValue = "00",
            readback = "00",
            state = JournalState.COMMITTED,
            trigger = "level",
            begunMs = at(LocalDate.of(2026, 11, 16), 9, 0),
            committedMs = at(LocalDate.of(2026, 11, 16), 9, 0, 1),
        ),
        JournalRecord(
            txnId = TxnId(3),
            featureId = "block_3g",
            actionId = "disable_3g",
            mechanism = "modem_request",
            target = "network_mode_preference",
            sim = SIM_2,
            prevValue = "ff",
            state = JournalState.ABORTED,
            trigger = "level",
            abortReason = "emergency_call_active",
            begunMs = at(LocalDate.of(2026, 11, 19), 20, 0),
        ),
    )

    // Downloads.

    /**
     * The download log, newest first: a data update and two map tiles, and one request to a host
     * that is not on the allow-list, which the downloader blocked. No request sends data.
     */
    public fun downloads(): List<DownloadLogEntry> = listOf(
        DownloadLogEntry(
            id = 4,
            tsMs = at(TODAY, 3, 0, 5),
            jobId = "data_update_2026_11_21",
            purpose = "data_update",
            host = "telemetry.example.com",
            path = "/collect",
            bytesIn = 0,
            blockedReason = "host_not_allowed",
        ),
        DownloadLogEntry(
            id = 3,
            tsMs = at(TODAY, 3, 0),
            jobId = "data_update_2026_11_21",
            purpose = "data_update",
            host = "data.example.org",
            path = "/bundles/cells-001-01.bin",
            bytesIn = 182_400,
            status = 200,
            durationMs = 840,
        ),
        DownloadLogEntry(
            id = 2,
            tsMs = at(RESTART_DAY, 19, 30, 2),
            jobId = "map_region_home",
            purpose = "map_region",
            host = "tiles.example.org",
            path = "/tiles/14/8192/8191.png",
            bytesIn = 48_210,
            status = 200,
            durationMs = 310,
            regionBox = "-0.01,-0.01,0.04,0.03",
        ),
        DownloadLogEntry(
            id = 1,
            tsMs = at(RESTART_DAY, 19, 30),
            jobId = "map_region_home",
            purpose = "map_region",
            host = "tiles.example.org",
            path = "/tiles/14/8192/8192.png",
            bytesIn = 51_870,
            status = 200,
            durationMs = 295,
            regionBox = "-0.01,-0.01,0.04,0.03",
        ),
    )
}
