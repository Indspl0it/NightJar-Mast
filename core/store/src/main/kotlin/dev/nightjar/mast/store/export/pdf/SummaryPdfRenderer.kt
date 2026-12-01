package dev.nightjar.mast.store.export.pdf

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.TextPaint
import dev.nightjar.mast.store.export.html.SummaryModel
import dev.nightjar.mast.store.export.html.SummaryStrings
import java.io.IOException
import java.io.OutputStream

/**
 * Writes `summary.pdf` from a [SummaryModel]: the same model as `summary.html`, laid out on A4 by
 * [SummaryPdfLayout] and painted with `android.graphics.pdf.PdfDocument`.
 *
 * The file holds only text and vector shapes: no image, no link, no form and no script.
 *
 * @param strings the text of the summary.
 * @param palette the colours ([PdfPalette.fromCss] of the summary style sheet).
 * @param rtl true for a right-to-left language.
 */
class SummaryPdfRenderer(
    strings: SummaryStrings,
    private val palette: PdfPalette,
    rtl: Boolean = false,
) {
    private val textPaints: Map<PdfStyle, TextPaint> = PdfStyle.entries.associateWith { textStyle ->
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = textStyle.size
            val family = if (textStyle.mono) Typeface.MONOSPACE else Typeface.DEFAULT
            typeface = Typeface.create(family, if (textStyle.bold) Typeface.BOLD else Typeface.NORMAL)
        }
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = RULE_WIDTH
    }

    /** The layout, measured with the fonts that paint the pages. */
    val layout: SummaryPdfLayout = SummaryPdfLayout(
        strings = strings,
        measurer = { text, style -> textPaints.getValue(style).measureText(text) },
        rtl = rtl,
    )

    /**
     * Writes the PDF of [model] to [out]. [out] stays open.
     *
     * @return the number of pages.
     * @throws IOException when [out] cannot be written.
     */
    @Throws(IOException::class)
    fun write(model: SummaryModel, out: OutputStream): Int {
        val pages = layout.pages(model)
        val document = PdfDocument()
        try {
            pages.forEachIndexed { index, page ->
                val info = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, index + 1).create()
                val pdfPage = document.startPage(info)
                paint(pdfPage.canvas, page)
                document.finishPage(pdfPage)
            }
            document.writeTo(out)
        } finally {
            document.close()
        }
        return pages.size
    }

    private fun paint(canvas: Canvas, page: PdfPage) {
        for (op in page.ops) {
            when (op) {
                is PdfOp.Text -> {
                    val paint = textPaints.getValue(op.style)
                    paint.color = palette.argb(op.ink)
                    canvas.drawText(op.text, op.x, op.baseline, paint)
                }
                is PdfOp.Box -> {
                    fill.color = palette.argb(op.ink)
                    canvas.drawRect(op.left, op.top, op.right, op.bottom, fill)
                }
                is PdfOp.Rule -> {
                    stroke.color = palette.argb(op.ink)
                    canvas.drawLine(op.x1, op.y1, op.x2, op.y2, stroke)
                }
                is PdfOp.Polygon -> {
                    val first = op.points.firstOrNull() ?: continue
                    val path = Path()
                    path.moveTo(first.x, first.y)
                    for (p in op.points.drop(1)) path.lineTo(p.x, p.y)
                    path.close()
                    fill.color = palette.argb(op.ink)
                    canvas.drawPath(path, fill)
                }
                is PdfOp.Dot -> {
                    fill.color = palette.argb(op.ink)
                    canvas.drawCircle(op.cx, op.cy, op.radius, fill)
                }
            }
        }
    }

    private companion object {
        val PAGE_WIDTH: Int = SummaryPdfLayout.PAGE_WIDTH.toInt()
        val PAGE_HEIGHT: Int = SummaryPdfLayout.PAGE_HEIGHT.toInt()
        const val RULE_WIDTH = 0.75f
    }
}
