package dev.nightjar.mast.ui.incident.detail.vm

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.IdentityRateBaseline
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.ui.incident.port.IncidentPrimaryAction
import dev.nightjar.mast.ui.incident.port.IncidentTexts
import nightjar.contract.v1.CellKey
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.ceil
import kotlin.math.floor

/** The modem events of one incident, or the fact that this build has no event store. */
internal class EventSnapshot(val available: Boolean, val items: List<EventItem>) {
    companion object {
        /** No event store on this build. */
        val UNAVAILABLE: EventSnapshot = EventSnapshot(false, emptyList())
    }
}

/** Everything the mapper reads besides the incident itself. */
internal class IncidentInputs(
    val tower: TowerDetail?,
    val journal: List<JournalRecord>,
    val timeline: TimelineDay?,
    val window: TimeSpan,
    val rate: IdentityRateBaseline?,
    val events: EventSnapshot,
    val texts: IncidentTexts?,
    val zone: ZoneId,
)

/** Builds the screen model of one incident. Bad or missing input gives fewer sections, never a throw. */
internal fun Incident.toDetail(inputs: IncidentInputs): IncidentDetail {
    val texts = inputs.texts
    // An incident of the whole device has no SIM. It never reads as SIM 1.
    val sim = sims.firstOrNull { !it.isDevice }?.index
    val onlySim = sims.singleOrNull()?.takeIf { !it.isDevice }
    val unique = signals.sortedBy { it.tsEpochMs }.distinctBy { it.reason }
    val reasons = unique
        .map {
            ReasonItem(
                text = reasonLine(it, texts),
                strength = it.signalClass.strength(),
                atMs = it.tsEpochMs,
                reason = it.reason,
                cellId = it.cellKey?.cellIdOrNull(),
                net = it.cellKey?.net_type,
            )
        }
        .sortedBy { it.strength.ordinal }
    val network = networkSpans(inputs.timeline, sim, inputs.window)
    val change = changeStep(inputs.journal, texts)
    val steps = buildList {
        unique.take(MAX_SIGNAL_STEPS).forEach { finding ->
            val strong = finding.signalClass.strength() == ReasonStrength.STRONG
            add(
                StepItem(
                    atMs = finding.tsEpochMs,
                    kind = if (strong) StepKind.FLAGGED else StepKind.EVENT,
                    text = reasonLine(finding, texts),
                    cellId = finding.cellKey?.cellIdOrNull(),
                    net = finding.cellKey?.net_type,
                    reason = finding.reason,
                ),
            )
        }
        change?.let(::add)
        returnStep(network, startEpochMs, endEpochMs, open)?.let(::add)
    }.sortedBy { it.atMs }
    // A SIM that sends its identity in clear is a SIM setting. No cell asked for it, so the screen
    // shows no request rate, no cell and no "Mark untrusted".
    val simSetting = isSimSetting(type, unique)
    val uniqueReasons = unique.map { it.reason }
    val cellProto = if (simSetting) null else cells.firstOrNull { CellKeys.fromProto(it) != null }
    val cell = cellProto?.let { proto -> cellOf(proto, inputs.tower) }
    val primary = (
        texts?.let { it.primaryAction(type, verdict, onlySim, uniqueReasons).toItem(it) }
            ?: if (texts == null && verdict == Verdict.LIKELY_ATTACK) {
                PrimaryActionItem(IncidentPrimaryAction.LOCKDOWN_FEATURE, null)
            } else {
                null
            }
        )?.takeUnless { simSetting && it.featureId == IncidentPrimaryAction.MARK_UNTRUSTED_FEATURE }
    return IncidentDetail(
        id = id.value,
        type = type,
        verdict = verdict,
        simIndex = sim,
        actionSimIndex = onlySim?.index,
        startMs = startEpochMs,
        endMs = endEpochMs,
        open = open,
        foldCount = foldCount,
        reasons = reasons,
        steps = steps,
        cell = cell,
        change = change,
        network = network,
        notEncrypted = if (type == IncidentType.ENCRYPTION_OFF) {
            listOf(startEpochMs..endEpochMs.coerceAtLeast(startEpochMs))
        } else {
            emptyList()
        },
        rate = if (type == IncidentType.SIM_ID_REQUESTED && !simSetting) {
            inputs.rate?.toHistory(inputs.zone, startEpochMs)
        } else {
            null
        },
        primary = primary,
        checkKey = texts?.checkOf(this)?.key,
        userVerdict = userVerdict,
        technical = technicalOf(inputs.events, change),
        simSetting = simSetting,
    )
}

/**
 * The finding reason of a SIM that sends its identity in clear. It is the reason key of the SIM
 * identity analyzer and the same text as the reason of the alert rule card.
 */
internal const val SUCI_CLEAR_REASON: String = "suci_null_scheme"

/**
 * True for an incident of the type SIM identity requested whose only reason is [SUCI_CLEAR_REASON]. An
 * incident that also holds another reason can be a real identity request, so it keeps the request
 * screen. An incident with no finding is not a SIM setting.
 */
internal fun isSimSetting(type: IncidentType, unique: List<Finding>): Boolean =
    type == IncidentType.SIM_ID_REQUESTED && unique.isNotEmpty() && unique.all { it.reason == SUCI_CLEAR_REASON }

private fun reasonLine(finding: Finding, texts: IncidentTexts?): String =
    texts?.reasonText(finding)?.takeIf { it.isNotBlank() } ?: plainReason(finding.reason)

private fun CellKey.cellIdOrNull(): Long? = cell_id.takeIf { it > 0 }

/**
 * The screen item of the primary action. A blank label counts as no label. Without a label, a feature
 * action takes the feature name; Lockdown and Mark untrusted use the labels of the screen.
 */
private fun IncidentPrimaryAction.toItem(texts: IncidentTexts): PrimaryActionItem? {
    if (featureId == IncidentPrimaryAction.REVIEW_FEATURE) return null
    val text = label?.takeIf { it.isNotBlank() }
    val named = when (featureId) {
        IncidentPrimaryAction.LOCKDOWN_FEATURE, IncidentPrimaryAction.MARK_UNTRUSTED_FEATURE -> text
        else -> text ?: texts.featureName(featureId)?.takeIf { it.isNotBlank() }
    }
    return PrimaryActionItem(featureId, named)
}

private fun networkSpans(timeline: TimelineDay?, sim: Int?, window: TimeSpan): List<NetSpan> =
    timeline?.tracks?.firstOrNull { it.sim.index == sim }?.segments.orEmpty()
        .filter { it.span.endMs > window.startMs && it.span.startMs < window.endMs }
        .map { NetSpan(maxOf(it.span.startMs, window.startMs), minOf(it.span.endMs, window.endMs), it.netType) }

/** The first change that NightJar made for the incident, or null when it made none. */
private fun changeStep(journal: List<JournalRecord>, texts: IncidentTexts?): StepItem? {
    val acted = journal.filter { it.state == JournalState.COMMITTED || it.revertedMs != null }
        .minByOrNull { it.committedMs ?: it.begunMs } ?: return null
    return StepItem(
        atMs = acted.committedMs ?: acted.begunMs,
        kind = StepKind.CHANGE,
        featureName = texts?.featureName(acted.featureId),
        revertedMs = acted.revertedMs,
    )
}

/**
 * The step "back on" another network type: the first span after the end of an ended incident when its
 * type differs from the type at the start of the incident. Null when there is no such span.
 */
private fun returnStep(network: List<NetSpan>, startMs: Long, endMs: Long, open: Boolean): StepItem? {
    if (open) return null
    val during = network.firstOrNull { it.startMs <= startMs && it.endMs > startMs }?.netType
    val after = network.firstOrNull { it.startMs >= endMs && it.netType != during } ?: return null
    return StepItem(atMs = after.startMs, kind = StepKind.RETURN, net = after.netType)
}

private fun cellOf(proto: CellKey, tower: TowerDetail?): IncidentCell? {
    val key = CellKeys.fromProto(proto) ?: return null
    // A cell with no cell ID has no cell section: the screen cannot name it.
    val cellId = proto.cell_id.takeIf { it > 0 } ?: return null
    val record = tower?.record
    return IncidentCell(
        cellKey = key,
        cellId = cellId,
        netType = tower?.tower?.netType ?: proto.net_type,
        placeName = tower?.tower?.let { it.placeName ?: it.localityName },
        state = tower?.tower?.state,
        latitude = record?.lat,
        longitude = record?.lon,
        firstSeenMs = record?.firstSeenMs,
        uncertaintyM = tower?.positionUncertaintyM ?: record?.rangeM,
        mcc = proto.mcc.ifBlank { null },
        mnc = proto.mnc.ifBlank { null },
        area = (proto.tac_or_lac.toLong() and UINT32_MAX).takeIf { it > 0 },
        // Absent means unknown. Channel 0 is a real channel (GSM ARFCN 0, EARFCN 0).
        arfcn = proto.arfcn?.takeIf { it >= 0 },
        band = proto.band.ifBlank { null },
    )
}

private fun technicalOf(events: EventSnapshot, change: StepItem?): TechnicalDetails {
    if (!events.available && change == null) return TechnicalDetails(false, emptyList(), emptyList())
    val rows = buildList {
        events.items.forEach { add(RawEvent(it.atMs, it.source, it.type, it.highlighted)) }
        if (change != null) {
            add(RawEvent(change.atMs, EventSource.JOURNAL, RawEvent.JOURNAL_APPLIED, false, change.featureName))
            change.revertedMs?.let {
                add(RawEvent(it, EventSource.JOURNAL, RawEvent.JOURNAL_REVERTED, false, change.featureName))
            }
        }
    }.sortedBy { it.atMs }
    val messages = events.items.mapNotNull { item ->
        messageWayOf(item.type)?.let { SequenceMessage(item.atMs, it, item.type, item.highlighted) }
    }
    return TechnicalDetails(
        available = events.available,
        events = rows.take(TechnicalDetails.MAX_ROWS),
        sequence = capSequence(messages),
        moreRows = (rows.size - TechnicalDetails.MAX_ROWS).coerceAtLeast(0),
    )
}

/** At most [MAX_SEQUENCE] messages: every flagged one first, then the earliest others, in time order. */
internal fun capSequence(messages: List<SequenceMessage>): List<SequenceMessage> {
    if (messages.size <= MAX_SEQUENCE) return messages
    val flagged = messages.filter { it.flagged }.take(MAX_SEQUENCE)
    val room = MAX_SEQUENCE - flagged.size
    val others = messages.filter { !it.flagged }.take(room)
    return (flagged + others).sortedBy { it.atMs }
}

/**
 * The identity request history of 7 days as bins of 3 hours in [zone]. The usual range is one band
 * for every bin: the lowest low and the highest high of the sums of the hour bands of a bin. Null
 * while the baseline learns, and when the history is empty.
 */
internal fun IdentityRateBaseline.toHistory(zone: ZoneId, incidentMs: Long): RateHistory? {
    if (learning || normal.isEmpty() || observed.isEmpty()) return null
    val perBin = RateHistory.BINS_PER_DAY
    val hoursPerBin = HOURS_PER_DAY / perBin
    val lastDay = Instant.ofEpochMilli(observed.last().startMs).atZone(zone).toLocalDate()
    val firstDay = lastDay.minusDays((DAYS - 1).toLong())
    val dayStarts = List(DAYS) { firstDay.plusDays(it.toLong()).atStartOfDay(zone).toInstant().toEpochMilli() }
    val sums = arrayOfNulls<Int>(DAYS * perBin)
    observed.forEach { hour ->
        val local = Instant.ofEpochMilli(hour.startMs).atZone(zone)
        val day = ChronoUnit.DAYS.between(firstDay, local.toLocalDate()).toInt()
        if (day !in 0 until DAYS) return@forEach
        val index = day * perBin + local.hour / hoursPerBin
        sums[index] = (sums[index] ?: 0) + hour.count
    }
    val byHour = normal.associate { it.hour to it }
    val bands = List(perBin) { bin ->
        val hours = (0 until hoursPerBin).mapNotNull { byHour[bin * hoursPerBin + it] }
        hours.sumOf { it.band.low } to hours.sumOf { it.band.high }
    }
    if (bands.all { it.second <= 0.0 }) return null
    val low = floor(bands.minOf { it.first }).toInt().coerceAtLeast(0)
    val high = ceil(bands.maxOf { it.second }).toInt().coerceAtLeast(low)
    val incident = Instant.ofEpochMilli(incidentMs).atZone(zone)
    val incidentDay = ChronoUnit.DAYS.between(firstDay, incident.toLocalDate()).toInt()
    val incidentBin = if (incidentDay in 0 until DAYS) incidentDay * perBin + incident.hour / hoursPerBin else -1
    return RateHistory(dayStarts, sums.toList(), low, high, incidentBin)
}

/**
 * The strength label of a finding: its signal class. Never the confidence of the evidence, which
 * says how well the source is known and not how much the finding counts. A corroboration signal
 * supports other signals and counts as weak.
 */
fun SignalClass.strength(): ReasonStrength = when (this) {
    SignalClass.STRONG -> ReasonStrength.STRONG
    SignalClass.MEDIUM -> ReasonStrength.MEDIUM
    SignalClass.WEAK, SignalClass.CORROBORATION -> ReasonStrength.WEAK
}

/** A reason as plain words: a code such as `cipher_off` becomes "Cipher off". */
fun plainReason(reason: String): String {
    val text = if (reason.any { it == ' ' }) reason else reason.replace('_', ' ').replace('-', ' ')
    return text.trim().replaceFirstChar { it.uppercaseChar() }
}

private const val MAX_SIGNAL_STEPS = 4
private const val MAX_SEQUENCE = 24
private const val DAYS = 7
private const val HOURS_PER_DAY = 24
private const val UINT32_MAX = 0xFFFF_FFFFL
