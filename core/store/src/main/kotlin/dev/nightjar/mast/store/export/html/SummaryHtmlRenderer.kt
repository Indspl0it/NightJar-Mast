package dev.nightjar.mast.store.export.html

import dev.nightjar.mast.store.export.redact.RedactionProfile
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Writes `summary.html` from a [SummaryModel].
 *
 * The page is self-contained: the style sheet and the charts are inline, it has no script, no image
 * file and no link, and its content security policy blocks every fetch. It loads the same with the
 * network off.
 *
 * The page is a plain technical report, the same as the PDF: a title, a header table (device model, time
 * range, file time, identifier masking), then for each incident a table (time, SIM, network, network
 * type, verdict, rule, findings, NightJar action) and the network type chart. The page ends with the
 * steps to verify the file.
 *
 * @param css the style sheet text ([SummaryCss.load]). It must not hold `</`, `@import` or `url(`,
 *   so it can neither end the style element nor fetch anything.
 * @param strings the text of the page.
 * @param languageTag the BCP 47 language of [strings], for the `lang` attribute.
 */
class SummaryHtmlRenderer(
    private val css: String,
    private val strings: SummaryStrings,
    private val languageTag: String = "en",
) {
    init {
        val lower = css.lowercase(Locale.ROOT)
        require("</" !in lower && "@import" !in lower && "url(" !in lower) {
            "The summary style sheet must not end the style element or fetch a resource"
        }
        require(LANGUAGE.matches(languageTag)) { "Not a language tag: $languageTag" }
    }

    /** The HTML text of [model]. */
    fun render(model: SummaryModel): String {
        val sb = StringBuilder(INITIAL_CAPACITY)
        sb.append("<!DOCTYPE html>\n<html lang=\"").append(languageTag).append("\">\n<head>\n")
        sb.append("<meta charset=\"utf-8\">\n")
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
        sb.append("<meta http-equiv=\"Content-Security-Policy\" content=\"").append(CSP).append("\">\n")
        sb.append("<title>").append(t(SummaryText.PDF_TITLE)).append("</title>\n")
        sb.append("<style>\n").append(css).append("\n</style>\n</head>\n<body>\n<main>\n")
        header(sb, model)
        if (model.incidents.isEmpty()) {
            sb.append("<p>").append(t(SummaryText.NO_INCIDENTS)).append("</p>\n")
        }
        for (incident in model.incidents) incident(sb, incident)
        verify(sb, model)
        sb.append("</main>\n</body>\n</html>\n")
        return sb.toString()
    }

    private fun header(sb: StringBuilder, model: SummaryModel) {
        sb.append("<h1>").append(t(SummaryText.PDF_TITLE)).append("</h1>\n")
        table(sb, headerRows(model))
    }

    private fun incident(sb: StringBuilder, incident: IncidentSummary) {
        val headingId = "incident-${incident.id}"
        sb.append("<section class=\"incident\" aria-labelledby=\"").append(headingId).append("\">\n")
        sb.append("<h2 id=\"").append(headingId).append("\">")
            .append(t(SummaryText.INCIDENT_HEADING, incident.id)).append("</h2>\n")
        table(sb, incidentRows(incident))
        sb.append("<h3>").append(t(SummaryText.PDF_CHART_CAPTION)).append("</h3>\n")
        sb.append(chart(incident.chart)).append('\n')
        sb.append("</section>\n")
    }

    /** A table of key and value rows. The keys are row headers; a line break in a value stays a line break. */
    private fun table(sb: StringBuilder, rows: List<Pair<String, String>>) {
        sb.append("<table>\n")
        for ((key, value) in rows) {
            sb.append("<tr><th scope=\"row\">").append(Html.escape(key)).append("</th><td>")
                .append(Html.escape(value).replace("\n", "<br>")).append("</td></tr>\n")
        }
        sb.append("</table>\n")
    }

    /** The key and value rows of the header block: device model, time range, file time and identifier masking. */
    internal fun headerRows(model: SummaryModel): List<Pair<String, String>> {
        val from = model.fromMs
        val to = model.toMs
        val range = if (from != null && to != null) {
            strings.get(SummaryText.PDF_TIME_CLOSED, utc(from), utc(to))
        } else {
            strings.get(SummaryText.PDF_RANGE_SELECTION)
        }
        val masking =
            if (model.redaction == RedactionProfile.UNREDACTED) SummaryText.PDF_MASKING_OFF else SummaryText.PDF_MASKING_ON
        return listOf(
            strings.get(SummaryText.PDF_KEY_DEVICE) to (model.deviceModel ?: strings.get(SummaryText.PDF_NOT_KNOWN)),
            strings.get(SummaryText.PDF_KEY_RANGE) to range,
            strings.get(SummaryText.PDF_KEY_CREATED) to utc(model.createdMs),
            strings.get(SummaryText.PDF_KEY_MASKING) to strings.get(masking),
        )
    }

    /** The key and value rows of one incident. A value that is not known reads "Not known"; no list reads "None". */
    internal fun incidentRows(incident: IncidentSummary): List<Pair<String, String>> {
        val notKnown = strings.get(SummaryText.PDF_NOT_KNOWN)
        val time = if (incident.open) {
            strings.get(SummaryText.PDF_TIME_OPEN, utc(incident.openedMs))
        } else {
            strings.get(SummaryText.PDF_TIME_CLOSED, utc(incident.openedMs), utc(incident.endMs))
        }
        val e = incident.evidence
        val findings = listOf(
            SummaryText.EVIDENCE_STRONG to e.strong,
            SummaryText.EVIDENCE_MEDIUM to e.medium,
            SummaryText.EVIDENCE_WEAK to e.weak,
        ).filter { (_, count) -> count > 0 }
            .joinToString(", ") { (label, count) -> strings.get(SummaryText.EVIDENCE_LINE, strings.get(label), count) }
        val actions = incident.actions.joinToString("\n") { a ->
            strings.get(SummaryText.ACTION_LINE, utc(a.tsMs), a.featureId, a.outcome)
        }
        return listOf(
            strings.get(SummaryText.PDF_KEY_TIME) to time,
            strings.get(SummaryText.PDF_KEY_SIM) to
                (incident.simIds.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: notKnown),
            strings.get(SummaryText.PDF_KEY_NETWORK) to (incident.network.plmn ?: notKnown),
            strings.get(SummaryText.PDF_KEY_TYPE) to
                (incident.network.level?.let { SvgCharts.label(it, strings) } ?: notKnown),
            strings.get(SummaryText.PDF_KEY_VERDICT) to strings.get(verdictText(incident.verdict)),
            strings.get(SummaryText.PDF_KEY_RULE) to strings.get(SummaryText.kind(incident.kindKey)),
            strings.get(SummaryText.PDF_KEY_FINDINGS) to findings.ifEmpty { strings.get(SummaryText.PDF_NONE) },
            strings.get(SummaryText.PDF_KEY_ACTION) to actions.ifEmpty { strings.get(SummaryText.PDF_NONE) },
        )
    }

    private fun verify(sb: StringBuilder, model: SummaryModel) {
        sb.append("<section class=\"incident\" aria-labelledby=\"verify\">\n")
        sb.append("<h2 id=\"verify\">").append(t(SummaryText.VERIFY_HEADING)).append("</h2>\n")
        for (step in listOf(SummaryText.VERIFY_STEP1, SummaryText.VERIFY_STEP2, SummaryText.VERIFY_STEP3)) {
            sb.append("<p>").append(t(step)).append("</p>\n")
        }
        val head = model.chainHead
        if (head != null) {
            sb.append("<p class=\"chain\">").append(t(SummaryText.VERIFY_CHAIN, model.recordCount, head)).append("</p>\n")
        }
        sb.append("</section>\n")
    }

    private fun chart(chart: StoryChart): String = when (chart) {
        is StoryChart.Ladder -> {
            val names = chart.points.map { SvgCharts.label(it.level, strings) }
            val shown = if (names.size > MAX_SUMMARY_STEPS) names.take(MAX_SUMMARY_STEPS) + "…" else names
            SvgCharts.ladder(chart, strings.get(SummaryText.CHART_LADDER_SUMMARY, shown.joinToString(", ")), strings, ::time)
        }
        StoryChart.None -> "<p class=\"note\">${t(SummaryText.CHART_NO_DATA)}</p>"
    }

    private fun verdictText(verdict: SummaryVerdict): SummaryText = when (verdict) {
        SummaryVerdict.LIKELY_ATTACK -> SummaryText.VERDICT_LIKELY_ATTACK
        SummaryVerdict.WORTH_A_LOOK -> SummaryText.VERDICT_WORTH_A_LOOK
        SummaryVerdict.INFO -> SummaryText.VERDICT_INFO
        SummaryVerdict.UNKNOWN -> SummaryText.VERDICT_UNKNOWN
    }

    private fun t(text: SummaryText, vararg args: Any): String = Html.escape(strings.get(text, *args))

    /** [ms] as `yyyy-MM-dd HH:mm`. The row keys and the chart axis say that the times are UTC. */
    internal fun utc(ms: Long): String = time(ms).removeSuffix(" UTC")

    /** [ms] as `yyyy-MM-dd HH:mm UTC`, or `?` when the time cannot be shown. */
    internal fun time(ms: Long): String = try {
        TIME.format(Instant.ofEpochMilli(ms))
    } catch (e: DateTimeException) {
        "?"
    } catch (e: ArithmeticException) {
        "?"
    }

    companion object {
        /** The content security policy of the page: no fetch of any kind, inline style only. */
        const val CSP: String = "default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'"

        private const val INITIAL_CAPACITY = 32 * 1024
        private const val MAX_SUMMARY_STEPS = 12
        private val LANGUAGE = Regex("^[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*$")
        private val TIME: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC)
    }
}
