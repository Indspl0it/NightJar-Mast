package dev.nightjar.mast.app.help

/** One piece of text in a line of a help page. */
sealed interface HelpInline {
    /** Plain text. */
    data class Text(val text: String) : HelpInline

    /** Strong text, written `**like this**`. */
    data class Bold(val text: String) : HelpInline

    /** A code span, written with backticks. It shows in the mono type. */
    data class Code(val text: String) : HelpInline

    /** A link to another bundled page. A link to anything else is plain [Text]. */
    data class PageLink(val text: String, val page: String) : HelpInline
}

/** One block of a help page. */
sealed interface HelpBlock {
    /** A heading of [level] 1 to 6. */
    data class Heading(val level: Int, val inlines: List<HelpInline>) : HelpBlock

    /** A paragraph. Lines of one paragraph are joined with spaces. */
    data class Paragraph(val inlines: List<HelpInline>) : HelpBlock

    /** A list with bullets. */
    data class Bullets(val items: List<List<HelpInline>>) : HelpBlock

    /** A numbered list that starts at [start]. */
    data class Numbered(val start: Int, val items: List<List<HelpInline>>) : HelpBlock

    /** A table. Every row has as many cells as the header. */
    data class Table(val header: List<List<HelpInline>>, val rows: List<List<List<HelpInline>>>) : HelpBlock

    /** A quoted paragraph. */
    data class Quote(val inlines: List<HelpInline>) : HelpBlock

    /** A block of code or preformatted text. */
    data class CodeBlock(val text: String) : HelpBlock

    /**
     * A screenshot on its own line. [asset] is the bundled image, or null when the link does not
     * point to a local image. The viewer then shows [alt] as text.
     */
    data class Image(val alt: String, val asset: String?) : HelpBlock
}

/**
 * Reads the Markdown subset that the user guide uses: headings, paragraphs, bullet and numbered
 * lists, tables, quotes, fenced code, images on their own line, strong text, code spans and links.
 * Anything else shows as plain text. It never fails on input: a broken construct reads as text.
 */
object HelpMarkdown {
    /** The most characters that a page may have. The rest of a longer page is not read. */
    const val MAX_CHARS: Int = 256 * 1024

    /** The most blocks that a page shows. */
    const val MAX_BLOCKS: Int = 2_000

    private val HEADING = Regex("""^(#{1,6})\s+(.*?)\s*#*\s*$""")
    private val BULLET = Regex("""^\s*[-*+]\s+(.*)$""")
    private val NUMBERED = Regex("""^\s*(\d{1,6})[.)]\s+(.*)$""")
    private val IMAGE = Regex("""^\s*!\[([^\]]*)]\(([^)\s]*)(?:\s+"[^"]*")?\)\s*$""")
    private val TABLE_SEPARATOR = Regex("""^\s*\|?\s*:?-{3,}:?\s*(\|\s*:?-{3,}:?\s*)*\|?\s*$""")

    /** The blocks of [markdown]. */
    fun parse(markdown: String): List<HelpBlock> {
        val text = if (markdown.length > MAX_CHARS) markdown.substring(0, MAX_CHARS) else markdown
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = ArrayList<HelpBlock>()
        var i = 0
        while (i < lines.size && blocks.size < MAX_BLOCKS) {
            val line = lines[i]
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> i++
                trimmed.startsWith("```") || trimmed.startsWith("~~~") -> {
                    val fence = trimmed.take(3)
                    val body = ArrayList<String>()
                    i++
                    while (i < lines.size && !lines[i].trim().startsWith(fence)) body += lines[i++]
                    if (i < lines.size) i++ // The closing fence.
                    blocks += HelpBlock.CodeBlock(body.joinToString("\n"))
                }
                HEADING.matches(trimmed) -> {
                    val match = HEADING.find(trimmed)!!
                    blocks += HelpBlock.Heading(match.groupValues[1].length, inlines(match.groupValues[2]))
                    i++
                }
                IMAGE.matches(line) -> {
                    val match = IMAGE.find(line)!!
                    blocks += HelpBlock.Image(match.groupValues[1].trim(), HelpPages.imageAssetFor(match.groupValues[2]))
                    i++
                }
                isTableStart(lines, i) -> {
                    val header = cells(lines[i])
                    i += 2
                    val rows = ArrayList<List<List<HelpInline>>>()
                    while (i < lines.size && lines[i].trim().startsWith("|")) {
                        val row = cells(lines[i])
                        rows += List(header.size) { column -> inlines(row.getOrElse(column) { "" }) }
                        i++
                    }
                    blocks += HelpBlock.Table(header.map { inlines(it) }, rows)
                }
                BULLET.matches(line) -> {
                    val items = ArrayList<List<HelpInline>>()
                    while (i < lines.size && BULLET.matches(lines[i])) {
                        items += inlines(BULLET.find(lines[i])!!.groupValues[1])
                        i++
                    }
                    blocks += HelpBlock.Bullets(items)
                }
                NUMBERED.matches(line) -> {
                    val start = NUMBERED.find(line)!!.groupValues[1].toIntOrNull() ?: 1
                    val items = ArrayList<List<HelpInline>>()
                    while (i < lines.size && NUMBERED.matches(lines[i])) {
                        items += inlines(NUMBERED.find(lines[i])!!.groupValues[2])
                        i++
                    }
                    blocks += HelpBlock.Numbered(start, items)
                }
                trimmed.startsWith(">") -> {
                    val parts = ArrayList<String>()
                    while (i < lines.size && lines[i].trim().startsWith(">")) {
                        parts += lines[i].trim().removePrefix(">").trim()
                        i++
                    }
                    blocks += HelpBlock.Quote(inlines(parts.filter { it.isNotEmpty() }.joinToString(" ")))
                }
                else -> {
                    val parts = ArrayList<String>()
                    while (i < lines.size && isParagraphLine(lines, i, first = parts.isEmpty())) {
                        parts += lines[i].trim()
                        i++
                    }
                    blocks += HelpBlock.Paragraph(inlines(parts.joinToString(" ")))
                }
            }
        }
        return blocks
    }

    private fun isParagraphLine(lines: List<String>, i: Int, first: Boolean): Boolean {
        val line = lines[i]
        val trimmed = line.trim()
        if (first) return true
        return trimmed.isNotEmpty() &&
            !HEADING.matches(trimmed) &&
            !BULLET.matches(line) &&
            !NUMBERED.matches(line) &&
            !trimmed.startsWith(">") &&
            !trimmed.startsWith("```") &&
            !trimmed.startsWith("~~~") &&
            !IMAGE.matches(line) &&
            !isTableStart(lines, i)
    }

    private fun isTableStart(lines: List<String>, i: Int): Boolean {
        val next = lines.getOrNull(i + 1) ?: return false
        return lines[i].trim().startsWith("|") && TABLE_SEPARATOR.matches(next)
    }

    /** The cells of a table row, without the outer pipes. An escaped pipe `\|` stays in the cell. */
    private fun cells(row: String): List<String> {
        val body = row.trim().removePrefix("|").let { if (it.endsWith("|") && !it.endsWith("\\|")) it.dropLast(1) else it }
        val out = ArrayList<String>()
        val current = StringBuilder()
        var j = 0
        while (j < body.length) {
            val c = body[j]
            when {
                c == '\\' && body.getOrNull(j + 1) == '|' -> {
                    current.append('|')
                    j++
                }
                c == '|' -> {
                    out += current.toString().trim()
                    current.clear()
                }
                else -> current.append(c)
            }
            j++
        }
        out += current.toString().trim()
        return out
    }

    /** The inline pieces of one line. Adjacent plain text joins into one piece. */
    fun inlines(source: String): List<HelpInline> {
        val out = ArrayList<HelpInline>()
        val plain = StringBuilder()
        fun flush() {
            if (plain.isNotEmpty()) {
                out += HelpInline.Text(plain.toString())
                plain.clear()
            }
        }
        var j = 0
        while (j < source.length) {
            val c = source[j]
            when {
                c == '\\' && j + 1 < source.length && source[j + 1] in ESCAPABLE -> {
                    plain.append(source[j + 1])
                    j += 2
                }
                c == '`' -> {
                    val end = source.indexOf('`', j + 1)
                    if (end > j + 1) {
                        flush()
                        out += HelpInline.Code(source.substring(j + 1, end))
                        j = end + 1
                    } else {
                        plain.append(c)
                        j++
                    }
                }
                c == '*' && source.startsWith("**", j) -> {
                    val end = source.indexOf("**", j + 2)
                    if (end > j + 2) {
                        flush()
                        out += HelpInline.Bold(plainText(source.substring(j + 2, end)))
                        j = end + 2
                    } else {
                        plain.append("**")
                        j += 2
                    }
                }
                c == '[' -> {
                    val close = source.indexOf(']', j + 1)
                    val open = close + 1
                    val end = if (close > j && source.getOrNull(open) == '(') source.indexOf(')', open + 1) else -1
                    if (end > open) {
                        flush()
                        val label = plainText(source.substring(j + 1, close))
                        val page = HelpPages.pageForLink(source.substring(open + 1, end).trim())
                        out += if (page != null) HelpInline.PageLink(label, page) else HelpInline.Text(label)
                        j = end + 1
                    } else {
                        plain.append(c)
                        j++
                    }
                }
                else -> {
                    plain.append(c)
                    j++
                }
            }
        }
        flush()
        // Join neighbouring plain pieces, for example after a link that became text.
        return out.fold(ArrayList()) { acc, piece ->
            val last = acc.lastOrNull()
            if (last is HelpInline.Text && piece is HelpInline.Text) {
                acc[acc.size - 1] = HelpInline.Text(last.text + piece.text)
            } else {
                acc += piece
            }
            acc
        }
    }

    /** [source] with its inline marks removed: the text of a label or strong text. */
    private fun plainText(source: String): String = inlines(source).joinToString("") { piece ->
        when (piece) {
            is HelpInline.Text -> piece.text
            is HelpInline.Bold -> piece.text
            is HelpInline.Code -> piece.text
            is HelpInline.PageLink -> piece.text
        }
    }

    private const val ESCAPABLE = "\\`*_[]()#+-.!|>"
}
