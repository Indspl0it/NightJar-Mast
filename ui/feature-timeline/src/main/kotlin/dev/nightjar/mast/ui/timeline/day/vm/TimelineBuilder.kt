package dev.nightjar.mast.ui.timeline.day.vm

import dev.nightjar.mast.core.api.model.detection.IncidentCategory
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.InfoFold
import dev.nightjar.mast.core.api.model.detection.InfoFolds
import dev.nightjar.mast.core.api.model.detection.InfoIncidentRef
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.RangeSummary
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineEvent
import dev.nightjar.mast.core.api.read.TimelineEventKind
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
 * [infoFolds] are the Info rows of the window from the incident store, or null when the store did not
 * answer: the list then folds the Info incidents of the day reads itself.
 */
internal class LoadedRange(
    val days: List<TimelineDay>,
    val summary: RangeSummary?,
    val changeTitleKeys: Map<String, String> = emptyMap(),
    val changes: List<ChangeEntry> = emptyList(),
    val installedDay: LocalDate? = null,
    val infoFolds: List<InfoFold>? = null,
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
    IncidentType.FORCED_2G, IncidentType.NETWORK_DOWNGRADED -> CheckKind.NETWORK_TYPE
    IncidentType.ENCRYPTION_OFF -> CheckKind.ENCRYPTION
    IncidentType.SIM_ID_REQUESTED -> CheckKind.IDENTITY_REQUESTS
    IncidentType.UNTRUSTED_TOWER -> CheckKind.CELL_IDENTITY
    IncidentType.LOCKED_OUT, IncidentType.SERVICE_DROPPED -> CheckKind.SERVICE
    IncidentType.LOCATION_REQUESTED -> CheckKind.LOCATION_REQUESTS
    IncidentType.SIM_COMMAND -> CheckKind.SIM
    IncidentType.FORWARDING_CHANGED -> CheckKind.CALL_FORWARDING
    IncidentType.MODEM_CRASHED -> CheckKind.MODEM
    IncidentType.DEVICE_INTEGRITY, null -> null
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
        tiles = tilesOf(events, loaded.summary, shares, allSims.size)
            .withSeries(bucketsOf(window, zone), nowMs, events, digests),
        rows = emptyList(),
        hiddenRows = 0,
        changeTitleKeys = loaded.changeTitleKeys,
        notEncryptedMs = observedDays.sumOf { day ->
            sims.sumOf { sim -> day.notEncrypted[sim.index].orEmpty().sumOf { it.last - it.first } }
        },
        encryptionKnown = sims.isNotEmpty() && observedDays.isNotEmpty() &&
            observedDays.all { day -> sims.all { it.index in day.encryptionSeen } },
    ).withRows(controls, events, infoFoldsOf(loaded, dayEvents, window, zone), zone)
}

/**
 * The Info folds of the window: the ones from the store, or, when the store did not answer, the ones
 * that the Info incidents of the day reads give (one finding for each incident). A fold of another day
 * than the window days never shows.
 */
private fun infoFoldsOf(
    loaded: LoadedRange,
    dayEvents: List<TimelineEvent>,
    window: TimelineWindow,
    zone: ZoneId,
): List<InfoFold> {
    val folds = loaded.infoFolds ?: infoFoldsOfEvents(dayEvents, zone)
    return folds.filter { !it.day.isBefore(window.from) && !it.day.isAfter(window.to) }
}

/** The Info folds of the Info incidents among [events]. Several events of one incident count once. */
internal fun infoFoldsOfEvents(events: List<TimelineEvent>, zone: ZoneId): List<InfoFold> {
    val refs = events
        .filter { it.kind == TimelineEventKind.INCIDENT && it.verdict.level() == RowLevel.INFO }
        .groupBy { it.incidentId }
        .mapNotNull { (id, list) ->
            val type = list.firstNotNullOfOrNull { it.incidentType }
            if (id == null || type == null) return@mapNotNull null
            InfoIncidentRef(
                id = id,
                type = type,
                sims = list.mapTo(HashSet()) { it.sim },
                startMs = list.minOf { it.atMs },
                endMs = list.maxOf { it.atMs },
                foldCount = 1,
            )
        }
    return InfoFolds.foldRefs(refs, zone)
}

private fun TimelineContent.Ready.withRows(
    controls: TimelineControls,
    events: List<TimelineEvent>,
    folds: List<InfoFold>,
    zone: ZoneId,
): TimelineContent.Ready {
    // The chips count what they show, so the counts use the scope but not the filter or the category.
    val scoped = events.filter { matches(it, TimelineFilter.ALL, controls.scope) }
    val scopedRows = foldEvents(scoped, zone)
    val scopedInfo = folds.filter { matchesFold(it, TimelineFilter.ALL, controls.scope, null) }.map { it.toRow() }
    val counts = countsOf(scopedRows, scopedInfo)

    val unfiltered = controls.filter == TimelineFilter.ALL && controls.category == null
    val shownRows = if (unfiltered) {
        scopedRows
    } else {
        foldEvents(events.filter { matches(it, controls.filter, controls.scope, controls.category) }, zone)
    }
    val shownInfo = folds.filter { matchesFold(it, controls.filter, controls.scope, controls.category) }.map { it.toRow() }
    val merged = mergeItems(shownRows, shownInfo, zone)
    val capped = merged.take(TimelineContent.MAX_ROWS)
    return copy(
        rows = capped.filterIsInstance<TimelineItem.Event>().map { it.row },
        infoRows = capped.filterIsInstance<TimelineItem.Info>().map { it.row },
        hiddenRows = merged.size - capped.size,
        counts = counts,
    )
}

/** The category that the chip of a row of the Record layer counts, or null. */
private fun categoryOfRow(row: TimelineRow): IncidentCategory? = when (row.kind) {
    TimelineEventKind.TOWER_CHANGE -> IncidentCategory.TOWERS
    TimelineEventKind.NETWORK_CHANGE, TimelineEventKind.SERVICE_LOST -> IncidentCategory.NETWORK
    TimelineEventKind.NIGHTJAR_CHANGE, TimelineEventKind.MODEM_RESTART -> IncidentCategory.PHONE
    else -> null
}

/** The rows of each chip. An alert is an incident row with the verdict Suspicious or Threat. */
internal fun countsOf(rows: List<TimelineRow>, infoRows: List<InfoRow>): TimelineCounts {
    val byCategory = IncidentCategory.entries.associateWith { 0 }.toMutableMap()
    var alerts = 0
    for (row in rows) {
        if (row.kind == TimelineEventKind.INCIDENT) {
            if (row.level == RowLevel.INFO) continue
            alerts++
            val category = row.incidentType?.category ?: continue
            byCategory[category] = byCategory.getValue(category) + 1
        } else {
            val category = categoryOfRow(row) ?: continue
            byCategory[category] = byCategory.getValue(category) + 1
        }
    }
    for (info in infoRows) byCategory[info.category] = byCategory.getValue(info.category) + 1
    return TimelineCounts(all = rows.size + infoRows.size, alerts = alerts, categories = byCategory)
}

/**
 * The event rows and the Info rows as one list, newest day first. Under one day the event rows come
 * first, newest first, then the Info rows, newest first.
 */
internal fun mergeItems(rows: List<TimelineRow>, infoRows: List<InfoRow>, zone: ZoneId): List<TimelineItem> {
    val items = ArrayList<TimelineItem>(rows.size + infoRows.size)
    rows.mapTo(items) { TimelineItem.Event(it, localDayOf(it.endMs, zone)) }
    infoRows.mapTo(items) { TimelineItem.Info(it) }
    return items.sortedWith(
        compareByDescending<TimelineItem> { it.day }
            .thenBy { it is TimelineItem.Info }
            .thenByDescending { it.atMs },
    )
}

/** The list row of a fold. */
internal fun InfoFold.toRow(): InfoRow = InfoRow(
    key = "info:$day:${type.key}:${InfoFolds.encodeSims(sims)}",
    day = day,
    type = type,
    simIndexes = sims.filterNot { it.isDevice }.map { it.index }.sorted(),
    count = count,
    firstMs = firstMs,
    lastMs = lastMs,
    incidentId = incidentIds.singleOrNull()?.value,
)

/**
 * True when the Info row of [fold] belongs in the list for [filter], [scope] and [category]. Only the
 * views that list everything, or one category, show Info rows: an Info row is never an alert. A cell
 * scope hides them, because a fold names no cell.
 */
internal fun matchesFold(
    fold: InfoFold,
    filter: TimelineFilter,
    scope: TimelineScope,
    category: IncidentCategory?,
): Boolean {
    if (filter != TimelineFilter.ALL) return false
    if (category != null && fold.category != category) return false
    if (scope.incidentId != null && fold.incidentIds.none { it.value == scope.incidentId }) return false
    if (scope.simSlot != null && fold.sims.none { it.isDevice || it.index == scope.simSlot }) return false
    if (scope.cellKey != null) return false
    if (scope.checkId != null) {
        val family = CheckKind.fromKey(scope.checkId)
        if (family == null || checkOf(fold.type) != family) return false
    }
    return true
}

/**
 * True when [event] belongs in the list for [filter], [scope] and [category]. A monitoring gap is never
 * an event of the list. The findings of an Info incident are never event rows: the Info rows hold
 * them. With a [category] only the rows of that category stay (see [categoryOf]).
 */
internal fun matches(
    event: TimelineEvent,
    filter: TimelineFilter,
    scope: TimelineScope,
    category: IncidentCategory? = null,
): Boolean {
    if (event.kind == TimelineEventKind.GAP) return false
    if (event.kind == TimelineEventKind.INCIDENT && event.verdict.level() == RowLevel.INFO) return false
    if (category != null && categoryOf(event) != category) return false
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
        TimelineFilter.ALL -> hasRow(event, scope)
        TimelineFilter.INCIDENTS -> event.kind == TimelineEventKind.INCIDENT
    }
}

/**
 * True when [event] is a row of the list. A change to a cell that is new, a change of network type and
 * a change that NightJar made are rows of the Record layer: they also show in the lanes and the charts,
 * and they are never alerts. A visit to a cell that is not new is a row only in a cell scope (the
 * "Show in Timeline" link of a cell): the visits to that cell are then the content of the list.
 */
private fun hasRow(event: TimelineEvent, scope: TimelineScope): Boolean = when (event.kind) {
    TimelineEventKind.TOWER_CHANGE -> scope.cellKey != null || event.tower?.state == TowerState.NEW
    else -> true
}

/**
 * What [event] is about: the category of the incident type, or, for an event of the Record layer, the
 * category that its chip counts. A change of network type is Network, a change to a cell is Cells, and
 * a change that NightJar made and a modem restart are Phone. An arrival has none.
 */
internal fun categoryOf(event: TimelineEvent): IncidentCategory? = when (event.kind) {
    TimelineEventKind.INCIDENT -> event.incidentType?.category
    TimelineEventKind.TOWER_CHANGE -> IncidentCategory.TOWERS
    TimelineEventKind.NETWORK_CHANGE, TimelineEventKind.SERVICE_LOST -> IncidentCategory.NETWORK
    TimelineEventKind.NIGHTJAR_CHANGE, TimelineEventKind.MODEM_RESTART -> IncidentCategory.PHONE
    TimelineEventKind.ARRIVAL, TimelineEventKind.GAP -> null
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
 * without a known network type is not counted.
 */
internal fun shareOf(sim: SimInfo, spans: List<NetSpan>, fromMs: Long, observedEnd: Long): SimShare {
    val known = HashMap<NetType, Long>()
    var cursor = fromMs
    for (span in spans.sortedBy { it.startMs }) {
        val start = maxOf(span.startMs, cursor)
        val end = minOf(span.endMs, observedEnd)
        if (end <= start) continue
        cursor = end
        if (span.netType.toChart() == null) continue
        known[span.netType] = (known[span.netType] ?: 0L) + (end - start)
    }
    return SimShare(sim, known)
}

/** The time of [share] on 2G. */
internal fun SimShare.twoGMs(): Long =
    timeMs.filterKeys { it.toChart() == ChartNetworkType.TwoG }.values.sum()

private fun tilesOf(
    events: List<TimelineEvent>,
    summary: RangeSummary?,
    shares: List<SimShare>,
    simCount: Int,
): List<TimelineTile> {
    val totals = summary?.totals
    val previous = summary?.previous
    val incidents = totals?.incidents?.toLong() ?: events
        .filter { it.kind == TimelineEventKind.INCIDENT && it.verdict.level() != RowLevel.INFO }
        .mapNotNull { it.incidentId?.value }.toSet().size.toLong()
    val newCells = totals?.newCells?.toLong() ?: events
        .filter { it.kind == TimelineEventKind.TOWER_CHANGE && it.tower?.state == TowerState.NEW }
        .mapNotNull { it.tower?.cellKey }.toSet().size.toLong()
    val changes = totals?.changes?.toLong() ?: events
        .count { it.kind == TimelineEventKind.NIGHTJAR_CHANGE }.toLong()
    // A SIM counts its own time, so one value never reads as more time than the range holds. With two
    // SIMs the tile shows the SIM with the most 2G time and names it.
    val twoG = shares.map { it.sim.index to it.twoGMs() }.maxByOrNull { it.second }
    val twoGPrevious = previous
        ?.takeIf { simCount <= 1 }
        ?.timeOnNetwork?.filter { it.netType.toChart() == ChartNetworkType.TwoG }?.sumOf { it.durationMs }
    return listOf(
        TimelineTile(TileKind.INCIDENTS, incidents, previous?.incidents?.toLong()),
        TimelineTile(
            TileKind.TWO_G,
            twoG?.second ?: 0L,
            twoGPrevious,
            simIndex = if (simCount > 1) twoG?.first else null,
        ),
        TimelineTile(TileKind.NEW_CELLS, newCells, previous?.newCells?.toLong()),
        TimelineTile(TileKind.NIGHTJAR_CHANGES, changes, previous?.changes?.toLong()),
    )
}

/**
 * The parts of [window] that a tile chart shows, oldest first, each as a start and end in epoch
 * milliseconds: the 24 hours of a one-day window, otherwise its days. A day with a clock change has
 * its real length.
 */
internal fun bucketsOf(window: TimelineWindow, zone: ZoneId): List<LongRange> {
    if (window.from == window.to) {
        val start = window.from.atStartOfDay(zone)
        return (0 until HOURS_PER_DAY).map { hour ->
            start.plusHours(hour.toLong()).toInstant().toEpochMilli() until
                start.plusHours(hour + 1L).toInstant().toEpochMilli()
        }
    }
    return generateSequence(window.from) { it.plusDays(1) }
        .takeWhile { !it.isAfter(window.to) }
        .map { day -> dayStartMs(day, zone) until dayStartMs(day.plusDays(1), zone) }
        .toList()
}

/** [this] tiles with the value of each part of the range from [buckets]. */
internal fun List<TimelineTile>.withSeries(
    buckets: List<LongRange>,
    nowMs: Long,
    events: List<TimelineEvent>,
    digests: List<DayDigest>,
): List<TimelineTile> {
    if (buckets.isEmpty()) return this
    val current = buckets.indexOfFirst { nowMs in it }
    fun indexOf(atMs: Long): Int = buckets.indexOfFirst { atMs in it }
    fun distinctPerBucket(kind: TimelineEventKind, keep: (TimelineEvent) -> Boolean, key: (TimelineEvent) -> Any?): List<Long> {
        val sets = List(buckets.size) { HashSet<Any>() }
        for (event in events) {
            if (event.kind != kind || !keep(event)) continue
            val index = indexOf(event.atMs)
            if (index >= 0) sets[index].add(key(event) ?: event.atMs)
        }
        return sets.map { it.size.toLong() }
    }
    return map { tile ->
        val series = when (tile.kind) {
            TileKind.INCIDENTS -> distinctPerBucket(
                TimelineEventKind.INCIDENT,
                { it.verdict.level() != RowLevel.INFO },
                { it.incidentId?.value },
            )
            TileKind.NEW_CELLS -> distinctPerBucket(
                TimelineEventKind.TOWER_CHANGE,
                { it.tower?.state == TowerState.NEW },
                { it.tower?.cellKey },
            )
            TileKind.NIGHTJAR_CHANGES -> {
                val counts = LongArray(buckets.size)
                digests.flatMap { it.changesMs }.forEach { at -> indexOf(at).takeIf { it >= 0 }?.let { counts[it]++ } }
                counts.toList()
            }
            TileKind.TWO_G -> twoGSeries(buckets, digests, tile.simIndex)
        }
        tile.copy(series = series, currentIndex = current)
    }
}

/** The 2G time in each bucket of the SIM [simIndex], or of the SIM with the most 2G time when null. */
private fun twoGSeries(buckets: List<LongRange>, digests: List<DayDigest>, simIndex: Int?): List<Long> {
    val bySim = digests.flatMap { digest -> digest.spans.entries }
        .groupBy({ it.key }, { it.value })
        .mapValues { (_, lists) -> lists.flatten().filter { it.netType.toChart() == ChartNetworkType.TwoG } }
    val spans = (simIndex?.let { bySim[it] } ?: bySim.values.maxByOrNull { list -> list.sumOf { it.endMs - it.startMs } })
        .orEmpty()
    return buckets.map { bucket ->
        val end = bucket.last + 1
        spans.sumOf { span -> (minOf(span.endMs, end) - maxOf(span.startMs, bucket.first)).coerceAtLeast(0L) }
    }
}

private const val HOURS_PER_DAY = 24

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
                state = event.tower?.state,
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
    if (event.kind == TimelineEventKind.ARRIVAL || event.kind == TimelineEventKind.NIGHTJAR_CHANGE ||
        event.kind == TimelineEventKind.MODEM_RESTART
    ) {
        return false
    }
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
