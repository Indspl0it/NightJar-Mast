package dev.nightjar.mast.ui.timeline.day.vm

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.RangeSummary
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineEvent
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.core.api.read.TowerTrust
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import nightjar.contract.v1.NetType
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * What the reads of one window returned. [summary] is null for one day, or when it is not available.
 * [changes] are the changes that NightJar made in the window, from the change journal.
 */
internal class LoadedRange(
    val days: List<TimelineDay>,
    val summary: RangeSummary?,
    val changeTitleKeys: Map<String, String> = emptyMap(),
    val changes: List<ChangeEntry> = emptyList(),
    val installedDay: LocalDate? = null,
)

/** The timeline events of the changes that NightJar made. A change for all SIMs belongs to the whole phone. */
internal fun changeEvents(changes: List<ChangeEntry>): List<TimelineEvent> = changes.map { change ->
    TimelineEvent(
        atMs = change.atMs,
        kind = TimelineEventKind.NIGHTJAR_CHANGE,
        sim = change.sim ?: SimSlot.DEVICE,
        change = change,
    )
}

/** The check family of an incident type, or null when the type belongs to no family. */
fun checkOf(type: IncidentType?): CheckKind? = when (type) {
    IncidentType.FORCED_2G -> CheckKind.NETWORK_TYPE
    IncidentType.ENCRYPTION_OFF -> CheckKind.ENCRYPTION
    IncidentType.SIM_ID_REQUESTED -> CheckKind.IDENTITY_REQUESTS
    IncidentType.UNTRUSTED_TOWER -> CheckKind.CELL_IDENTITY
    IncidentType.LOCKED_OUT, IncidentType.SERVICE_DROPPED -> CheckKind.SERVICE
    IncidentType.LOCATION_REQUESTED -> CheckKind.LOCATION_REQUESTS
    IncidentType.SIM_COMMAND -> CheckKind.SIM
    IncidentType.FORWARDING_CHANGED -> CheckKind.CALL_FORWARDING
    IncidentType.MODEM_CRASHED -> CheckKind.MODEM
    IncidentType.DEVICE_INTEGRITY, IncidentType.INFO_ONLY, null -> null
}

/** The epoch millisecond of the start of [day] in [zone]. */
internal fun dayStartMs(day: LocalDate, zone: ZoneId): Long = day.atStartOfDay(zone).toInstant().toEpochMilli()

/** Builds the state of one window from what the reads returned. */
internal fun buildReady(
    window: TimelineWindow,
    controls: TimelineControls,
    loaded: LoadedRange,
    zone: ZoneId,
    nowMs: Long,
    today: LocalDate,
): TimelineContent.Ready {
    val fromMs = dayStartMs(window.from, zone)
    val windowEndMs = dayStartMs(window.to.plusDays(1), zone)
    val observedEnd = minOf(windowEndMs, nowMs).coerceAtLeast(fromMs)
    val observedMs = observedEnd - fromMs

    val byDay = loaded.days.associateBy { it.day }
    val digests = generateSequence(window.from) { it.plusDays(1) }
        .takeWhile { !it.isAfter(window.to) }
        .map { day -> byDay[day]?.let(::digestOf) ?: emptyDigest(day) }
        .map { digest -> digest.withChanges(loaded.changes, zone).inScope(controls.scope.simSlot) }
        .map { digest -> if (loaded.installedDay?.let { digest.day.isBefore(it) } == true) digest.copy(notInstalled = true) else digest }
        .toList()

    val allSims = simsOf(loaded.days)
    val sims = allSims.filter { controls.scope.simSlot == null || it.index == controls.scope.simSlot }
    val shares = sims.map { sim ->
        val spans = digests.flatMap { it.spans[sim.index].orEmpty() }
        shareOf(sim, spans, fromMs, observedEnd)
    }

    val gaps = mergedGaps(loaded.days, fromMs, observedEnd)
    val notWatchingMs = gaps.sumOf { it.second - it.first }
    val dayEvents = loaded.days.flatMap { it.events }
    val known = dayEvents.mapNotNullTo(HashSet()) { it.change }
    val events = dayEvents + changeEvents(loaded.changes.filter { it !in known })
    val observedDays = digests.filter { !it.day.isAfter(today) }

    return TimelineContent.Ready(
        today = today,
        zone = zone,
        nowMs = nowMs,
        sims = sims,
        days = digests,
        shares = shares,
        tiles = tilesOf(window.range, events, loaded.summary, shares, allSims.size, notWatchingMs, observedMs),
        rows = emptyList(),
        hiddenRows = 0,
        notWatchingMs = notWatchingMs,
        watched = observedMs > 0 && notWatchingMs < observedMs,
        changeTitleKeys = loaded.changeTitleKeys,
        notEncryptedMs = observedDays.sumOf { day ->
            sims.sumOf { sim -> day.notEncrypted[sim.index].orEmpty().sumOf { it.last - it.first } }
        },
        encryptionKnown = sims.isNotEmpty() && observedDays.isNotEmpty() &&
            observedDays.all { day -> sims.all { it.index in day.encryptionSeen } },
    ).withRows(controls, events, gaps, windowEndMs, nowMs, zone)
}

private fun TimelineContent.Ready.withRows(
    controls: TimelineControls,
    events: List<TimelineEvent>,
    gaps: List<Pair<Long, Long>>,
    windowEndMs: Long,
    nowMs: Long,
    zone: ZoneId,
): TimelineContent.Ready {
    val kept = events.filter { matches(it, controls.filter, controls.scope) }
    val all = rowsOf(foldEvents(kept, zone), gapRows(gaps, windowEndMs, nowMs, controls))
    val capped = all.take(TimelineContent.MAX_ROWS)
    return copy(rows = capped, hiddenRows = all.size - capped.size)
}

/** True when [event] belongs in the list for [filter] and [scope]. A gap is never an event of the list. */
internal fun matches(event: TimelineEvent, filter: TimelineFilter, scope: TimelineScope): Boolean {
    if (event.kind == TimelineEventKind.GAP) return false
    if (scope.incidentId != null && event.incidentId?.value != scope.incidentId) return false
    if (scope.simSlot != null && !event.sim.isDevice && event.sim.index != scope.simSlot) return false
    if (scope.cellKey != null && event.tower?.cellKey != scope.cellKey) return false
    if (scope.checkId != null) {
        val family = CheckKind.fromKey(scope.checkId)
        if (event.kind != TimelineEventKind.INCIDENT || family == null || checkOf(event.incidentType) != family) {
            return false
        }
    }
    return when (filter) {
        TimelineFilter.ALL -> true
        TimelineFilter.INCIDENTS -> event.kind == TimelineEventKind.INCIDENT
        TimelineFilter.NETWORK -> event.kind == TimelineEventKind.NETWORK_CHANGE
        TimelineFilter.CELLS -> event.kind == TimelineEventKind.TOWER_CHANGE
        TimelineFilter.CHANGES -> event.kind == TimelineEventKind.NIGHTJAR_CHANGE
        TimelineFilter.GAPS -> false
    }
}

/** The gap rows belong to the whole phone: scopes that name an incident, a cell or a check hide them. */
private fun gapRows(
    gaps: List<Pair<Long, Long>>,
    windowEndMs: Long,
    nowMs: Long,
    controls: TimelineControls,
): List<TimelineRow> {
    val scope = controls.scope
    val shown = (controls.filter == TimelineFilter.ALL || controls.filter == TimelineFilter.GAPS) &&
        scope.incidentId == null && scope.cellKey == null && scope.checkId == null
    if (!shown) return emptyList()
    val rows = ArrayList<TimelineRow>()
    for ((start, end) in gaps) {
        val ongoing = end >= nowMs
        rows += gapRow("gap:$start", start, end, ongoing = ongoing, resume = false)
        // The end of a gap inside the window is a row where watching starts again.
        if (!ongoing && end < windowEndMs) rows += gapRow("resume:$end", end, end, ongoing = false, resume = true)
    }
    return rows
}

private fun gapRow(key: String, start: Long, end: Long, ongoing: Boolean, resume: Boolean) = TimelineRow(
    key = key,
    kind = TimelineEventKind.GAP,
    level = RowLevel.INFO,
    simIndex = -1,
    startMs = start,
    endMs = end,
    count = 1,
    incidentId = null,
    incidentType = null,
    towerName = null,
    fromNetType = null,
    toNetType = null,
    protectedByAction = false,
    gapOngoing = ongoing,
    gapResume = resume,
)

/** Rows in list order: newest first. A gap sorts by where it starts, the rest by their latest time. */
private fun rowsOf(folded: List<TimelineRow>, gapRows: List<TimelineRow>): List<TimelineRow> =
    (folded + gapRows).sortedByDescending { if (it.kind == TimelineEventKind.GAP && !it.gapResume) it.startMs else it.endMs }

/** The union of the blind spans and gap events of the days, merged, clipped to the observed time. */
internal fun mergedGaps(days: List<TimelineDay>, fromMs: Long, observedEnd: Long): List<Pair<Long, Long>> {
    val raw = ArrayList<Pair<Long, Long>>()
    for (day in days) {
        day.blindSpans.forEach { raw += it.startMs to it.endMs }
        day.events.filter { it.kind == TimelineEventKind.GAP }.forEach { raw += it.atMs to (it.gapEndMs ?: observedEnd) }
    }
    val merged = ArrayList<Pair<Long, Long>>()
    for ((start, end) in raw.map { maxOf(it.first, fromMs) to minOf(it.second, observedEnd) }
        .filter { it.second > it.first }
        .sortedBy { it.first }) {
        val last = merged.lastOrNull()
        if (last != null && start <= last.second) {
            merged[merged.size - 1] = last.first to maxOf(last.second, end)
        } else {
            merged += start to end
        }
    }
    return merged
}

internal fun emptyDigest(day: LocalDate) = DayDigest(day, emptyMap(), emptyMap(), emptyList(), emptyList())

/** The digest for one SIM: marks of other SIMs leave. A mark of the whole phone stays. Null keeps all. */
private fun DayDigest.inScope(simSlot: Int?): DayDigest =
    if (simSlot == null) this else copy(marks = marks.filter { it.simIndex < 0 || it.simIndex == simSlot })

/** The chart data of one day. */
internal fun digestOf(day: TimelineDay): DayDigest {
    val spans = day.tracks.associate { track ->
        track.sim.index to track.segments.map { NetSpan(it.span.startMs, it.span.endMs, it.netType) }
    }
    val cellChanges = day.events.filter { it.kind == TimelineEventKind.TOWER_CHANGE }
        .groupBy { it.sim.index }
        .mapValues { (_, list) -> list.map { it.atMs } }
    val marks = day.events.filter { it.kind == TimelineEventKind.INCIDENT }.mapNotNull { event ->
        val level = event.verdict.level()
        if (level == RowLevel.INFO) null else LaneMark(event.atMs, event.sim.index, level, event.incidentType)
    }
    val changes = day.events.filter { it.kind == TimelineEventKind.NIGHTJAR_CHANGE }.map { it.atMs }
    val notEncrypted = day.tracks.associate { track ->
        track.sim.index to track.notEncrypted.map { it.startMs..it.endMs }
    }.filterValues { it.isNotEmpty() }
    val seen = day.tracks.filter { it.encryptionSeen }.map { it.sim.index }.toSet()
    return DayDigest(day.day, spans, cellChanges, marks, changes, notEncrypted, seen)
}

/** [digest] with the times of the changes that NightJar made on its day, from the change journal. */
internal fun DayDigest.withChanges(changes: List<ChangeEntry>, zone: ZoneId): DayDigest {
    val own = changes.filter { localDayOf(it.atMs, zone) == day }.map { it.atMs }
    return if (own.isEmpty()) this else copy(changesMs = (changesMs + own).distinct().sorted())
}

/** The SIMs of the days in slot order. A carrier name comes from the newest day that has one. */
internal fun simsOf(days: List<TimelineDay>): List<SimInfo> {
    val names = sortedMapOf<Int, String?>()
    for (day in days.sortedBy { it.day }) {
        for (track in day.tracks) {
            names[track.sim.index] = track.carrierName ?: names[track.sim.index]
        }
    }
    return names.map { (index, name) -> SimInfo(index, name) }
}

/**
 * The time of one SIM on each network type between [fromMs] and [observedEnd]. Spans are cut at the
 * window and cut where they overlap, so a SIM never counts for more time than the window holds. Time
 * without a known network type is [SimShare.unknownMs].
 */
internal fun shareOf(sim: SimInfo, spans: List<NetSpan>, fromMs: Long, observedEnd: Long): SimShare {
    val known = HashMap<NetType, Long>()
    var cursor = fromMs
    var knownMs = 0L
    for (span in spans.sortedBy { it.startMs }) {
        val start = maxOf(span.startMs, cursor)
        val end = minOf(span.endMs, observedEnd)
        if (end <= start) continue
        cursor = end
        if (span.netType.toChart() == null) continue
        known[span.netType] = (known[span.netType] ?: 0L) + (end - start)
        knownMs += end - start
    }
    return SimShare(sim, known, (observedEnd - fromMs - knownMs).coerceAtLeast(0L))
}

/** The time of [share] on 2G. */
internal fun SimShare.twoGMs(): Long =
    timeMs.filterKeys { it.toChart() == ChartNetworkType.TwoG }.values.sum()

private fun tilesOf(
    range: TimelineRange,
    events: List<TimelineEvent>,
    summary: RangeSummary?,
    shares: List<SimShare>,
    simCount: Int,
    notWatchingMs: Long,
    observedMs: Long,
): List<TimelineTile> {
    val totals = summary?.totals
    val previous = summary?.previous
    val incidents = totals?.incidents?.toLong() ?: events
        .filter { it.kind == TimelineEventKind.INCIDENT && it.verdict.level() != RowLevel.INFO }
        .mapNotNull { it.incidentId?.value }.toSet().size.toLong()
    // A day with a gap and no incident: how long NightJar did not watch, and how long it watched with
    // no incident. Nothing else on such a day needs a tile.
    if (range == TimelineRange.DAY && notWatchingMs > 0L && incidents == 0L) {
        return listOf(
            TimelineTile(TileKind.NOT_WATCHING, notWatchingMs),
            TimelineTile(TileKind.WATCHED_CLEAR, (observedMs - notWatchingMs).coerceAtLeast(0L)),
        )
    }
    val newCells = totals?.newCells?.toLong() ?: events
        .filter { it.kind == TimelineEventKind.TOWER_CHANGE && it.tower?.trust == TowerTrust.NEW }
        .mapNotNull { it.tower?.cellKey }.toSet().size.toLong()
    // A SIM counts its own time, so one value never reads as more time than the range holds. With two
    // SIMs the tile shows the SIM with the most 2G time and names it.
    val twoG = shares.map { it.sim.index to it.twoGMs() }.maxByOrNull { it.second }
    val twoGPrevious = previous
        ?.takeIf { simCount <= 1 }
        ?.timeOnNetwork?.filter { it.netType.toChart() == ChartNetworkType.TwoG }?.sumOf { it.durationMs }
    val tiles = arrayListOf(
        TimelineTile(TileKind.INCIDENTS, incidents, previous?.incidents?.toLong()),
        TimelineTile(
            TileKind.TWO_G,
            twoG?.second ?: 0L,
            twoGPrevious,
            simIndex = if (simCount > 1) twoG?.first else null,
        ),
        TimelineTile(TileKind.NEW_CELLS, newCells, previous?.newCells?.toLong()),
    )
    // Four tiles in two equal rows: the not monitored time shows even when it is 0.
    tiles += TimelineTile(TileKind.NOT_WATCHING, notWatchingMs, previous?.blindMs)
    return tiles
}

/**
 * Folds repeats into one row, newest first. Two neighbouring events fold when they belong to the same
 * incident, or, without an incident, when they have the same kind and SIM on the same day and the
 * same change. A cell change folds with another cell change of the same network type. An arrival and
 * a change that NightJar made never fold.
 */
fun foldEvents(events: List<TimelineEvent>, zone: ZoneId = ZoneOffset.UTC): List<TimelineRow> {
    val sorted = events.sortedByDescending { it.atMs }
    val rows = ArrayList<TimelineRow>()
    val keys = HashSet<String>()
    for (event in sorted) {
        val last = rows.lastOrNull()
        if (last != null && sameFold(last, event, zone)) {
            rows[rows.size - 1] = last.copy(
                startMs = minOf(last.startMs, event.atMs),
                count = last.count + 1,
                level = maxLevel(last.level, event.verdict.level()),
                protectedByAction = last.protectedByAction || event.protectedByAction,
            )
        } else {
            val base = "${event.kind}:${event.incidentId?.value ?: event.atMs}:${event.sim.index}"
            var key = base
            var suffix = 1
            while (!keys.add(key)) key = "$base#${suffix++}"
            rows += TimelineRow(
                key = key,
                kind = event.kind,
                level = event.verdict.level(),
                simIndex = event.sim.index,
                startMs = event.atMs,
                endMs = event.atMs,
                count = 1,
                incidentId = event.incidentId?.value,
                incidentType = event.incidentType,
                towerName = event.tower?.let { it.placeName ?: it.localityName },
                fromNetType = event.fromNetType,
                toNetType = event.toNetType,
                protectedByAction = event.protectedByAction,
                arrivalMcc = event.arrivalMcc,
                arrivalPlace = event.arrivalPlace,
                towerNet = event.tower?.netType,
                trust = event.tower?.trust,
                cellKey = event.tower?.cellKey,
                change = event.change,
            )
        }
    }
    return rows
}

private fun sameFold(row: TimelineRow, event: TimelineEvent, zone: ZoneId): Boolean {
    val id = event.incidentId?.value
    if (id != null || row.incidentId != null) return id == row.incidentId
    if (event.kind != row.kind) return false
    if (event.kind == TimelineEventKind.ARRIVAL || event.kind == TimelineEventKind.NIGHTJAR_CHANGE) return false
    if (row.simIndex != event.sim.index) return false
    if (localDayOf(row.startMs, zone) != localDayOf(event.atMs, zone)) return false
    return when (event.kind) {
        TimelineEventKind.NETWORK_CHANGE ->
            row.fromNetType == event.fromNetType && row.toNetType == event.toNetType
        TimelineEventKind.TOWER_CHANGE -> row.towerNet == event.tower?.netType
        else -> true
    }
}

private fun maxLevel(a: RowLevel, b: RowLevel): RowLevel = if (a.ordinal <= b.ordinal) a else b

/** The local day of [ms] in [zone]. */
internal fun localDayOf(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
