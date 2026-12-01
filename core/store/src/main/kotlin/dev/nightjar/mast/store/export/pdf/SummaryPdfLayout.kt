package dev.nightjar.mast.store.export.pdf

import dev.nightjar.mast.store.export.html.IncidentSummary
import dev.nightjar.mast.store.export.html.NetLevel
import dev.nightjar.mast.store.export.html.StoryChart
import dev.nightjar.mast.store.export.html.SummaryHtmlRenderer
import dev.nightjar.mast.store.export.html.SummaryModel
import dev.nightjar.mast.store.export.html.SummaryStrings
import dev.nightjar.mast.store.export.html.SummaryText
import dev.nightjar.mast.store.export.html.SvgCharts

/**
 * Lays out the PDF report of a [SummaryModel] on A4 pages.
 *
 * The PDF shows the same model as `summary.html`, so it shows the same facts with the same
 * redaction: the model holds only checked codes, counts, times and `MCC-MNC` network codes, and
 * the layout adds only the summary text resources. No record text reaches a page.
 *
 * The report is plain and technical. Page order: the title and one header block of key and value
 * rows (device model, time range, file time, identifier masking), then each incident. An incident is
 * a heading, a table of key and value rows (time, SIM, network, network type, verdict, rule, findings,
 * NightJar action) and the network type chart with a text summary under it. Each incident after the
 * first starts on a new page, and a long incident goes on to the next page. The steps to verify the
 * file come last; they move to a new page when they do not fit. Every page has its number at the bottom.
 *
 * @param strings the text of the summary.
 * @param measurer the text widths of the font that paints the pages.
 * @param rtl true for a right-to-left language: text lines align to the right margin. The chart
 *   time axis still runs from left to right.
 */
class SummaryPdfLayout(
    private val strings: SummaryStrings,
    private val measurer: TextMeasurer,
    private val rtl: Boolean = false,
) {
    // The HTML renderer owns the sentence of what, where and when and the time format. The PDF
    // uses the same functions, so both files say the same words. Its style sheet is not used.
    private val shared = SummaryHtmlRenderer(css = "", strings = strings)

    /** The pages of [model]. Always at least one page. */
    fun pages(model: SummaryModel): List<PdfPage> {
        val b = PageBuilder()
        header(b, model)
        if (model.incidents.isEmpty()) b.paragraph(strings.get(SummaryText.NO_INCIDENTS), PdfStyle.BODY)
        model.incidents.forEachIndexed { index, incident ->
            if (index > 0) b.newPage()
            incident(b, incident)
        }
        verify(b, model)
        return b.finish()
    }

    private fun header(b: PageBuilder, model: SummaryModel) {
        b.paragraph(strings.get(SummaryText.PDF_TITLE), PdfStyle.TITLE, gapAfter = SMALL_GAP)
        b.rows(shared.headerRows(model))
        b.gap(SECTION_GAP)
    }

    private fun incident(b: PageBuilder, incident: IncidentSummary) {
        b.keepWith(PdfStyle.HEADING.lineHeight + SMALL_GAP + ROW_PAD + PdfStyle.BODY.lineHeight)
        b.paragraph(strings.get(SummaryText.INCIDENT_HEADING, incident.id), PdfStyle.HEADING, gapAfter = SMALL_GAP)
        b.rows(shared.incidentRows(incident))
        b.gap(SECTION_GAP)

        subheading(b, SummaryText.PDF_CHART_CAPTION, CHART_HEIGHT)
        chart(b, incident.chart)
        b.gap(SECTION_GAP)
    }

    private fun verify(b: PageBuilder, model: SummaryModel) {
        val steps = listOf(SummaryText.VERIFY_STEP1, SummaryText.VERIFY_STEP2, SummaryText.VERIFY_STEP3)
            .map { strings.get(it) }
        val head = model.chainHead
        val chain = head?.let { strings.get(SummaryText.VERIFY_CHAIN, model.recordCount, it) }
        // Keep the section on one page when it fits on a page at all.
        val needed = PdfStyle.HEADING.lineHeight + SMALL_GAP +
            steps.sumOf { b.height(it, PdfStyle.BODY).toDouble() + PARAGRAPH_GAP }.toFloat() +
            (chain?.let { b.height(it, PdfStyle.HASH) } ?: 0f)
        b.keepWith(needed)
        b.paragraph(strings.get(SummaryText.VERIFY_HEADING), PdfStyle.HEADING, gapAfter = SMALL_GAP)
        for (step in steps) b.paragraph(step, PdfStyle.BODY)
        if (chain != null) b.paragraph(chain, PdfStyle.HASH, PdfInk.TEXT2)
    }

    private fun subheading(b: PageBuilder, text: SummaryText, keepWith: Float = PdfStyle.BODY.lineHeight) {
        b.keepWith(PdfStyle.SUBHEADING.lineHeight + keepWith)
        b.paragraph(strings.get(text), PdfStyle.SUBHEADING, gapAfter = SMALL_GAP)
    }

    private fun chart(b: PageBuilder, chart: StoryChart) {
        when (chart) {
            is StoryChart.Ladder -> {
                val names = chart.points.map { SvgCharts.label(it.level, strings) }
                val shown = if (names.size > MAX_SUMMARY_STEPS) names.take(MAX_SUMMARY_STEPS) + "…" else names
                val summary = strings.get(SummaryText.CHART_LADDER_SUMMARY, shown.joinToString(", "))
                b.keepWith(CHART_HEIGHT + b.height(summary, PdfStyle.NOTE))
                ladder(b, chart)
                b.paragraph(summary, PdfStyle.NOTE, PdfInk.TEXT2)
            }
            StoryChart.None -> b.paragraph(strings.get(SummaryText.CHART_NO_DATA), PdfStyle.NOTE, PdfInk.TEXT2)
        }
    }

    /** The ladder: one row per network level, one bar for each time the phone stayed on a level. */
    private fun ladder(b: PageBuilder, chart: StoryChart.Ladder) {
        val top = b.y
        val levels = NetLevel.entries
        val labels = levels.map { SvgCharts.label(it, strings) }
        val plotLeft = plotLeft(labels.maxOf { measurer.width(it, PdfStyle.CHART) })
        val plotBottom = top + CHART_HEIGHT - AXIS_HEIGHT
        val rowH = (plotBottom - top) / levels.size
        // Doubles avoid a Long overflow for far-apart times.
        val span = chart.toMs.toDouble() - chart.fromMs.toDouble()
        fun x(ts: Long): Float {
            val fraction = ((ts.toDouble() - chart.fromMs.toDouble()) / span).coerceIn(0.0, 1.0)
            return plotLeft + (fraction * (RIGHT - plotLeft)).toFloat()
        }
        levels.forEachIndexed { i, level ->
            val rowTop = top + i * rowH
            b.add(PdfOp.Rule(plotLeft, rowTop + rowH, RIGHT, rowTop + rowH, PdfInk.LINE))
            b.add(PdfOp.Text(LEFT, rowTop + rowH * LABEL_BASELINE, labels[i], PdfStyle.CHART, PdfInk.TEXT3))
        }
        chart.points.forEachIndexed { i, p ->
            val start = x(p.tsMs)
            val end = chart.points.getOrNull(i + 1)?.let { x(it.tsMs) } ?: x(chart.toMs)
            val right = maxOf(start + MIN_BAR, end).coerceAtMost(RIGHT)
            val barTop = top + p.level.ordinal * rowH + rowH * BAR_INSET
            val barBottom = barTop + rowH * (1 - 2 * BAR_INSET)
            b.add(PdfOp.Box(minOf(start, right - MIN_BAR), barTop, right, barBottom, ink(p.level)))
        }
        axis(b, plotLeft, plotBottom, chart.fromMs, chart.toMs)
        b.gap(CHART_HEIGHT + SMALL_GAP)
    }

    /** The start time, the axis name and the end time under the plot. */
    private fun axis(b: PageBuilder, plotLeft: Float, plotBottom: Float, from: Long, to: Long) {
        val baseline = plotBottom + AXIS_HEIGHT - AXIS_DESCENT
        val start = time(from)
        val end = time(to)
        val name = strings.get(SummaryText.CHART_TIME_AXIS)
        val style = PdfStyle.CHART
        b.add(PdfOp.Text(plotLeft, baseline, start, style, PdfInk.TEXT3))
        b.add(PdfOp.Text(RIGHT - measurer.width(end, style), baseline, end, style, PdfInk.TEXT3))
        val nameWidth = measurer.width(name, style)
        val middle = (plotLeft + RIGHT) / 2 - nameWidth / 2
        // The axis name is left out when it would run into a time.
        if (middle > plotLeft + measurer.width(start, style) + SHAPE_GAP &&
            middle + nameWidth < RIGHT - measurer.width(end, style) - SHAPE_GAP
        ) {
            b.add(PdfOp.Text(middle, baseline, name, style, PdfInk.TEXT3))
        }
    }

    private fun plotLeft(labelWidth: Float): Float = LEFT + minOf(labelWidth + SHAPE_GAP, CONTENT_WIDTH / 3)

    private fun ink(level: NetLevel): PdfInk = when (level) {
        NetLevel.NR -> PdfInk.NET_5G
        NetLevel.LTE -> PdfInk.NET_4G
        NetLevel.UMTS -> PdfInk.NET_3G
        NetLevel.GSM -> PdfInk.NET_2G
        NetLevel.SATELLITE -> PdfInk.NEUTRAL
    }

    private fun time(ms: Long): String = shared.time(ms)

    /** Lines of text broken at spaces to fit [width]. A word wider than [width] breaks between characters. */
    internal fun wrap(text: String, style: PdfStyle, width: Float): List<String> {
        val out = mutableListOf<String>()
        for (paragraph in clean(text).split('\n')) {
            var line = ""
            for (word in paragraph.split(' ')) {
                if (word.isEmpty()) continue
                val candidate = if (line.isEmpty()) word else "$line $word"
                if (measurer.width(candidate, style) <= width) {
                    line = candidate
                    continue
                }
                if (line.isNotEmpty()) out += line
                line = if (measurer.width(word, style) <= width) word else breakWord(word, style, width, out)
            }
            out += line
        }
        return out
    }

    /** Adds the full-width pieces of [word] to [out] and returns the last piece. */
    private fun breakWord(word: String, style: PdfStyle, width: Float, out: MutableList<String>): String {
        val piece = StringBuilder()
        var i = 0
        while (i < word.length) {
            val cp = word.codePointAt(i)
            val ch = String(Character.toChars(cp))
            if (piece.isNotEmpty() && measurer.width(piece.toString() + ch, style) > width) {
                out += piece.toString()
                piece.setLength(0)
            }
            piece.append(ch)
            i += Character.charCount(cp)
        }
        return piece.toString()
    }

    /** Control characters other than the line end become spaces, so they never reach the page. */
    private fun clean(text: String): String = buildString(text.length) {
        for (c in text) append(if (c < ' ' && c != '\n') ' ' else c)
    }

    /** Collects the steps of each page and moves to a new page when the next block does not fit. */
    private inner class PageBuilder {
        private val pages = mutableListOf<List<PdfOp>>()
        private var ops = mutableListOf<PdfOp>()

        /** The top of the free space on the current page. */
        var y: Float = TOP
            private set

        fun add(op: PdfOp) {
            ops += op
        }

        fun gap(height: Float) {
            y += height
        }

        fun newPage() {
            pages += ops
            ops = mutableListOf()
            y = TOP
        }

        /** Starts a new page when [height] does not fit below [y] and the page holds something. */
        fun ensure(height: Float) {
            if (y + height > BOTTOM && y > TOP) newPage()
        }

        /** Keeps the next [height] points on one page: a new page when they do not fit and would fit on a page. */
        fun keepWith(height: Float) {
            if (height <= BOTTOM - TOP) ensure(height)
        }

        /** The height of [text] in [style] at the full content width. */
        fun height(text: String, style: PdfStyle): Float = wrap(text, style, CONTENT_WIDTH).size * style.lineHeight

        fun paragraph(text: String, style: PdfStyle, ink: PdfInk = PdfInk.TEXT1, gapAfter: Float = PARAGRAPH_GAP) {
            lines(text, style, ink, indent = 0f)
            y += gapAfter
        }

        /**
         * A table of key and value rows. The key is on the start side in `text2`, the value next to it,
         * and a faint rule closes each row. A long value wraps inside its column. A row stays on one
         * page when it fits on a page; a taller row, such as a long list of actions, goes on line by line
         * to the next page.
         */
        fun rows(rows: List<Pair<String, String>>) {
            val style = PdfStyle.BODY
            val valueWidth = CONTENT_WIDTH - KEY_WIDTH - COLUMN_GAP
            for ((key, value) in rows) {
                val keyLines = wrap(key, style, KEY_WIDTH)
                val valueLines = wrap(value, style, valueWidth)
                val count = maxOf(keyLines.size, valueLines.size)
                val fits = count * style.lineHeight + ROW_PAD <= BOTTOM - TOP
                if (fits) keepWith(count * style.lineHeight + ROW_PAD)
                for (i in 0 until count) {
                    if (!fits) ensure(style.lineHeight)
                    keyLines.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let { line ->
                        val x = if (rtl) RIGHT - measurer.width(line, style) else LEFT
                        add(PdfOp.Text(x, y + style.size, line, style, PdfInk.TEXT2))
                    }
                    valueLines.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let { line ->
                        val x = if (rtl) RIGHT - KEY_WIDTH - COLUMN_GAP - measurer.width(line, style) else LEFT + KEY_WIDTH + COLUMN_GAP
                        add(PdfOp.Text(x, y + style.size, line, style, PdfInk.TEXT1))
                    }
                    y += style.lineHeight
                }
                ensure(ROW_PAD)
                y += ROW_PAD / 2
                add(PdfOp.Rule(LEFT, y, RIGHT, y, PdfInk.LINE))
                y += ROW_PAD / 2
            }
        }

        /** One list item: a bullet on the start side and the text indented. */
        fun bullet(text: String) {
            val style = PdfStyle.BODY
            ensure(style.lineHeight)
            val mark = "•"
            val markX = if (rtl) RIGHT - measurer.width(mark, style) else LEFT
            add(PdfOp.Text(markX, y + style.size, mark, style, PdfInk.TEXT2))
            lines(text, style, PdfInk.TEXT1, indent = BULLET_INDENT)
        }

        private fun lines(text: String, style: PdfStyle, ink: PdfInk, indent: Float) {
            val width = CONTENT_WIDTH - indent
            for (line in wrap(text, style, width)) {
                ensure(style.lineHeight)
                if (line.isNotEmpty()) {
                    val x = if (rtl) RIGHT - indent - measurer.width(line, style) else LEFT + indent
                    add(PdfOp.Text(x, y + style.size, line, style, ink))
                }
                y += style.lineHeight
            }
        }

        /** The pages, each with its number at the bottom. */
        fun finish(): List<PdfPage> {
            pages += ops
            val total = pages.size
            return pages.mapIndexed { index, pageOps ->
                val number = "${index + 1} / $total"
                val x = PAGE_WIDTH / 2 - measurer.width(number, PdfStyle.META) / 2
                PdfPage(pageOps + PdfOp.Text(x, FOOTER_BASELINE, number, PdfStyle.META, PdfInk.TEXT3))
            }
        }
    }

    companion object {
        /** A4 width in points. */
        const val PAGE_WIDTH: Float = 595f

        /** A4 height in points. */
        const val PAGE_HEIGHT: Float = 842f

        /** The left margin and the start of every line. */
        const val LEFT: Float = 48f

        /** The right end of every line. */
        const val RIGHT: Float = PAGE_WIDTH - 48f

        /** The top of the content on every page. */
        const val TOP: Float = 56f

        /** The lowest point that content may reach. The page number is below it. */
        const val BOTTOM: Float = PAGE_HEIGHT - 64f

        /** The width of a full line. */
        const val CONTENT_WIDTH: Float = RIGHT - LEFT

        /** The height of an incident chart with its time axis. */
        const val CHART_HEIGHT: Float = 150f

        private const val FOOTER_BASELINE = PAGE_HEIGHT - 32f
        private const val SMALL_GAP = 4f
        private const val PARAGRAPH_GAP = 6f
        private const val SECTION_GAP = 16f
        private const val SHAPE_GAP = 6f
        private const val KEY_WIDTH = 130f
        private const val COLUMN_GAP = 12f
        private const val ROW_PAD = 8f
        private const val BULLET_INDENT = 14f
        private const val AXIS_HEIGHT = 18f
        private const val AXIS_DESCENT = 4f
        private const val LABEL_BASELINE = 0.65f
        private const val MIN_BAR = 1.5f
        private const val BAR_INSET = 0.2f
        private const val MAX_SUMMARY_STEPS = 12
    }
}
