package dev.nightjar.mast.research.livelog.ui

import dev.nightjar.mast.research.livelog.data.ConsoleLine
import dev.nightjar.mast.research.livelog.data.ConsoleSource

/**
 * One row of the live log: one line, or a run of identical lines that came one after the other.
 *
 * @property key The ID of the first line of the run. It stays the same while the run grows.
 * @property atMs The arrival time of the newest line of the run.
 * @property message The main text. For an event it is the event name. It can hold identifiers; the
 * screen masks it for display.
 * @property detail The muted second text of an event row, for example `qualcomm · seq 1175`, from the
 * newest line of the run. Null for every other source.
 * @property count How many lines the run holds. 1 for a single line.
 */
data class LogRow(
    val key: Long,
    val atMs: Long,
    val sim: Int,
    val source: ConsoleSource,
    val message: String,
    val detail: String?,
    val count: Int,
)

/**
 * Turns the lines of the console into rows. A line with the same source, SIM and message as the line
 * before it joins that row and raises its [LogRow.count]. Two event lines count as the same message
 * when their event name and backend match; the sequence number differs on every event, so it stays
 * out of the comparison and shows from the newest line.
 */
internal fun buildLogRows(lines: List<ConsoleLine>): List<LogRow> {
    val rows = ArrayList<LogRow>(lines.size)
    var sameAs: String? = null
    for (line in lines) {
        val parts = if (line.source == ConsoleSource.EVENT) splitEvent(line.text) else null
        val message = parts?.name ?: line.text
        val detail = parts?.detail
        val identity = parts?.identity ?: line.text
        val last = rows.lastOrNull()
        if (last != null && last.source == line.source && last.sim == line.sim && identity == sameAs) {
            rows[rows.lastIndex] = last.copy(atMs = line.atMs, detail = detail, count = last.count + 1)
        } else {
            rows += LogRow(line.id, line.atMs, line.sim, line.source, message, detail, 1)
            sameAs = identity
        }
    }
    return rows
}

private class EventParts(val name: String, val detail: String, val identity: String)

/** Splits `name · backend · seq N` into the event name and the muted detail. Other text stays whole. */
private fun splitEvent(text: String): EventParts? {
    val first = text.indexOf(SEPARATOR)
    if (first <= 0) return null
    val second = text.indexOf(SEPARATOR, first + SEPARATOR.length)
    val name = text.substring(0, first)
    val backend = if (second < 0) text.substring(first + SEPARATOR.length) else text.substring(first + SEPARATOR.length, second)
    return EventParts(name = name, detail = text.substring(first + SEPARATOR.length), identity = name + SEPARATOR + backend)
}

private const val SEPARATOR = " · "
