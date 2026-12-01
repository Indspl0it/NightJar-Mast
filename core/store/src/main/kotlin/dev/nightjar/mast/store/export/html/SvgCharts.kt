package dev.nightjar.mast.store.export.html

import java.util.Locale

/**
 * Draws the incident charts as inline SVG. The colours come from classes of the inline style sheet
 * (network-type ramp, neutral band), so the SVG holds no colour value and keeps the colour budget:
 * no severity colour in a chart.
 *
 * Each chart has `role="img"`, a title and a text summary, so a screen reader can read it.
 */
internal object SvgCharts {
    const val WIDTH: Int = 640
    const val HEIGHT: Int = 200
    private const val LEFT = 72
    private const val RIGHT = 12
    private const val TOP = 12
    private const val BOTTOM = 28
    private const val PLOT_W = WIDTH - LEFT - RIGHT
    private const val PLOT_H = HEIGHT - TOP - BOTTOM

    /** The CSS class of each network level. */
    fun cssClass(level: NetLevel): String = when (level) {
        NetLevel.NR -> "net-5g"
        NetLevel.LTE -> "net-4g"
        NetLevel.UMTS -> "net-3g"
        NetLevel.GSM -> "net-2g"
        NetLevel.SATELLITE -> "net-other"
    }

    /** The short label of each network level. */
    fun label(level: NetLevel, strings: SummaryStrings): String = when (level) {
        NetLevel.NR -> "5G"
        NetLevel.LTE -> "4G"
        NetLevel.UMTS -> "3G"
        NetLevel.GSM -> "2G"
        NetLevel.SATELLITE -> strings.get(SummaryText.NET_SATELLITE)
    }

    /** The ladder: one row per network level, one bar for each time the phone stayed on a level. */
    fun ladder(chart: StoryChart.Ladder, summary: String, strings: SummaryStrings, time: (Long) -> String): String {
        val levels = NetLevel.entries
        val rowH = PLOT_H.toDouble() / levels.size
        // Doubles avoid a Long overflow for far-apart times.
        val span = chart.toMs.toDouble() - chart.fromMs.toDouble()
        fun x(ts: Long): Double = LEFT + ((ts.toDouble() - chart.fromMs.toDouble()) / span).coerceIn(0.0, 1.0) * PLOT_W
        val sb = StringBuilder()
        open(sb, summary)
        levels.forEachIndexed { i, level ->
            val y = TOP + i * rowH
            sb.append("<line class=\"grid\" x1=\"$LEFT\" y1=\"${n(y + rowH)}\" x2=\"${LEFT + PLOT_W}\" y2=\"${n(y + rowH)}\"/>")
            sb.append("<text class=\"axis-label\" x=\"4\" y=\"${n(y + rowH * 0.65)}\">")
                .append(Html.escape(label(level, strings))).append("</text>")
        }
        chart.points.forEachIndexed { i, p ->
            val start = x(p.tsMs)
            val end = chart.points.getOrNull(i + 1)?.let { x(it.tsMs) } ?: x(chart.toMs)
            val w = maxOf(MIN_BAR, end - start)
            val y = TOP + p.level.ordinal * rowH + rowH * BAR_INSET
            sb.append("<rect class=\"${cssClass(p.level)}\" x=\"${n(start)}\" y=\"${n(y)}\" width=\"${n(w)}\" ")
                .append("height=\"${n(rowH * (1 - 2 * BAR_INSET))}\" rx=\"2\"/>")
        }
        axis(sb, chart.fromMs, chart.toMs, strings, time)
        return sb.append("</svg>").toString()
    }

    private fun open(sb: StringBuilder, summary: String) {
        val text = Html.escape(summary)
        // Inline SVG in HTML needs no namespace attribute, so the file holds no address at all.
        sb.append("<svg class=\"chart\" viewBox=\"0 0 $WIDTH $HEIGHT\" ")
            .append("role=\"img\" aria-label=\"").append(text).append("\">")
            .append("<title>").append(text).append("</title>")
    }

    private fun axis(sb: StringBuilder, from: Long, to: Long, strings: SummaryStrings, time: (Long) -> String) {
        val y = HEIGHT - 8
        sb.append("<text class=\"axis-label\" x=\"$LEFT\" y=\"$y\">").append(Html.escape(time(from))).append("</text>")
        sb.append("<text class=\"axis-label\" x=\"${LEFT + PLOT_W}\" y=\"$y\" text-anchor=\"end\">")
            .append(Html.escape(time(to))).append("</text>")
        sb.append("<text class=\"axis-label\" x=\"${LEFT + PLOT_W / 2}\" y=\"$y\" text-anchor=\"middle\">")
            .append(Html.escape(strings.get(SummaryText.CHART_TIME_AXIS))).append("</text>")
    }

    private fun n(v: Double): String = String.format(Locale.ROOT, "%.1f", v)

    private const val MIN_BAR = 1.5
    private const val BAR_INSET = 0.2
}

/** HTML text escaping. */
internal object Html {
    /** [text] safe inside an element or a quoted attribute. */
    fun escape(text: String): String {
        val sb = StringBuilder(text.length + 8)
        for (c in text) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&#39;")
                else -> if (c < ' ' && c != '\n' && c != '\t') sb.append(' ') else sb.append(c)
            }
        }
        return sb.toString()
    }
}
