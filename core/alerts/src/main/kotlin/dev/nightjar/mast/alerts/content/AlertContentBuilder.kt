package dev.nightjar.mast.alerts.content

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerStrings
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.SignalClass
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** The user texts of an analyzer, by analyzer ID. Null when the analyzer is not known. */
fun interface AnalyzerTexts {
    fun of(analyzerId: String): AnalyzerStrings?
}

/**
 * What the phone knows about the tower of an incident, from its own history.
 *
 * @property firstSeenMs when the phone first saw the tower, or null when not known.
 * @property daysSeen on how many separate days the phone used the tower, or null when not known.
 */
data class TowerFacts(val firstSeenMs: Long?, val daysSeen: Int?)

/**
 * Builds the [AlertContent] of an incident.
 *
 * - The title, the summary, the action and the honest limit come from the rule card of the
 *   incident type ([IncidentRuleCards]).
 * - The "Can also happen when" lines are the innocent causes of the analyzers behind the
 *   findings, in the order of the findings, without repeats. When none gives one, the rule card's
 *   default line is used and [warn] is called (a lint warning).
 * - The evidence has one line per analyzer: its title and the strongest weight of its findings,
 *   strongest first.
 * - The tower phrase follows the first-seen age and the familiarity of the tower; with no facts
 *   there is no tower phrase.
 *
 * @param texts the user texts of the analyzers.
 * @param zone the time zone of the device, for the "when" phrase.
 * @param locale the locale for the time and the date in the "when" phrase.
 * @param warn receives lint warnings. It never gets an identifier.
 */
class AlertContentBuilder(
    private val texts: AnalyzerTexts,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val locale: () -> Locale = Locale::getDefault,
    private val warn: (String) -> Unit = {},
) {
    /** Builds the content of [incident] at [level], with [tower] facts and the time [nowMs]. */
    fun build(incident: Incident, tower: TowerFacts?, nowMs: Long, level: AlertLevel): AlertContent {
        val findings = incident.signals
        val reasons = findings.map { it.reason }
        val card = IncidentRuleCards.of(incident.type, reasons)
        val content = AlertContent(
            level = AlertLevel.TECHNICAL,
            incidentId = incident.id.value,
            verdict = incident.verdict,
            title = card.title,
            sim = simLabel(incident),
            tower = towerPhrase(tower, nowMs)?.let { TextRef(it.key) },
            whenPhrase = whenPhrase(incident.endEpochMs, nowMs),
            summary = card.summary,
            harmless = harmless(findings, card, incident),
            action = IncidentRuleCards.primaryAction(
                incident.type,
                incident.verdict,
                incident.sims.singleOrNull(),
                reasons,
            ),
            evidence = evidence(findings),
            gates = gates(incident, findings),
            gateIds = incident.gatesApplied.sortedBy { it.id },
            honestLimit = card.honestLimit,
            technical = TechnicalDetail(
                analyzers = findings.map { AnalyzerRef(it.analyzerId, it.analyzerVersion) }.distinct(),
                evidenceEventIds = findings.flatMap { it.evidenceSeqs }.distinct(),
            ),
            cell = cellRef(incident),
            startEpochMs = incident.startEpochMs.takeIf { it > 0L },
            endEpochMs = incident.endEpochMs.takeIf { !incident.open && it > 0L },
            reasons = reasons.distinct(),
        )
        return content.at(level)
    }

    /** "Cell 50117" for the first cell of [incident] that has a cell ID. Null when none has one. */
    private fun cellRef(incident: Incident): TextRef? {
        val id = incident.cells.firstOrNull { it.cell_id != 0L }?.cell_id ?: return null
        return TextRef(CELL, listOf(java.lang.Long.toUnsignedString(id)))
    }

    private fun harmless(findings: List<Finding>, card: IncidentRuleCard, incident: Incident): List<TextRef> {
        val lines = findings
            .flatMap { texts.of(it.analyzerId)?.innocentCauses.orEmpty() }
            .map { it.key }
            .distinct()
            .map { TextRef(it) }
        if (lines.isNotEmpty()) return lines
        warn("No harmless line from the analyzers of a ${incident.type.key} incident. The rule card default is used.")
        return listOf(card.defaultHarmless)
    }

    private fun evidence(findings: List<Finding>): List<EvidenceLine> = findings
        .groupBy { it.analyzerId }
        .map { (analyzerId, group) ->
            val title = texts.of(analyzerId)?.title?.key ?: UNKNOWN_SIGNAL
            EvidenceLine(TextRef(title), group.maxOf { weight(it.signalClass) })
        }
        .sortedByDescending { it.weight }

    private fun gates(incident: Incident, findings: List<Finding>): List<TextRef> {
        val applied = incident.gatesApplied
        return applied.sortedBy { it.id }.map { gate ->
            val explained = findings.asSequence()
                .flatMap { it.gatesEvaluated.asSequence() }
                .firstOrNull { it.id == gate && it.fired }
                ?.explanationKey
            TextRef(explained ?: "alert_gate_${gate.id}")
        }
    }

    private fun whenPhrase(atMs: Long, nowMs: Long): TextRef {
        val age = nowMs - atMs
        if (age < MINUTE_MS) return TextRef(WHEN_JUST_NOW)
        if (age < HOUR_MS) return TextRef(WHEN_MINUTES, listOf((age / MINUTE_MS).toString()))
        val zoneId = zone()
        val at = Instant.ofEpochMilli(atMs).atZone(zoneId)
        val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val time = at.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale()))
        val day: LocalDate = at.toLocalDate()
        return when (day) {
            today -> TextRef(WHEN_TODAY, listOf(time))
            today.minusDays(1) -> TextRef(WHEN_YESTERDAY, listOf(time))
            else -> {
                val date = at.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale()))
                TextRef(WHEN_DATE, listOf(date))
            }
        }
    }

    companion object {
        const val WHEN_JUST_NOW: String = "alert_when_just_now"
        const val WHEN_MINUTES: String = "alert_when_minutes"
        const val WHEN_TODAY: String = "alert_when_today"
        const val WHEN_YESTERDAY: String = "alert_when_yesterday"
        const val WHEN_DATE: String = "alert_when_date"
        const val UNKNOWN_SIGNAL: String = "alert_signal_unknown"
        const val SIM_ONE: String = "alert_sim_one"
        const val SIM_BOTH: String = "alert_sim_both"
        const val SIM_DEVICE: String = "alert_sim_device"
        const val CELL: String = "alert_cell"

        /** A tower first seen less than this long ago is new. */
        const val NEW_TOWER_MS: Long = 24L * 60 * 60 * 1_000

        /** A tower used on fewer separate days than this is one the phone rarely uses. */
        const val RARE_DAYS: Int = 5

        private const val MINUTE_MS: Long = 60_000L
        private const val HOUR_MS: Long = 60L * MINUTE_MS

        /**
         * The tower phrase: new when first seen less than [NEW_TOWER_MS] ago or used on at most
         * one day, rare when used on fewer than [RARE_DAYS] days, usual otherwise. Null when the
         * facts are not known.
         */
        fun towerPhrase(tower: TowerFacts?, nowMs: Long): TowerPhrase? {
            if (tower == null) return null
            val first = tower.firstSeenMs
            val days = tower.daysSeen
            if (first == null && days == null) return null
            return when {
                first != null && nowMs - first < NEW_TOWER_MS -> TowerPhrase.NEW
                days != null && days <= 1 -> TowerPhrase.NEW
                days == null -> null
                days < RARE_DAYS -> TowerPhrase.RARE
                else -> TowerPhrase.USUAL
            }
        }

        /** The weight of a signal class. A corroboration counts as weak. */
        fun weight(signalClass: SignalClass): EvidenceWeight = when (signalClass) {
            SignalClass.STRONG -> EvidenceWeight.STRONG
            SignalClass.MEDIUM -> EvidenceWeight.MEDIUM
            SignalClass.WEAK, SignalClass.CORROBORATION -> EvidenceWeight.WEAK
        }

        /** The SIM label of [incident]: this phone, one SIM (by number) or both SIMs. */
        fun simLabel(incident: Incident): SimLabel {
            val sims = incident.sims
            if (sims.any { it.isDevice }) return SimLabel(TextRef(SIM_DEVICE), SimChip.DEVICE)
            if (sims.size > 1) return SimLabel(TextRef(SIM_BOTH), SimChip.BOTH_SIMS)
            val index = sims.first().index
            val chip = when (index) {
                0 -> SimChip.SIM_1
                1 -> SimChip.SIM_2
                else -> SimChip.OTHER_SIM
            }
            return SimLabel(TextRef(SIM_ONE, listOf((index + 1).toString())), chip)
        }
    }
}
