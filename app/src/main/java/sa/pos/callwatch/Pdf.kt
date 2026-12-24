package sa.pos.callwatch

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import java.io.File

/** A4, right to left. The header of a table is repeated on every page. */
object Pdf {
    private const val W = 595
    private const val H = 842
    private const val MARGIN = 40

    fun write(file: File, d: Document) {
        val doc = PdfDocument()
        try {
            val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 11f }
            val bold = TextPaint(paint).apply { typeface = Typeface.DEFAULT_BOLD }
            val title = TextPaint(bold).apply { textSize = 16f }
            val line = Paint().apply { color = Color.GRAY; strokeWidth = 0.5f }
            val shade = Paint().apply { color = 0xFFEDEDED.toInt() }
            var number = 1
            var page = doc.startPage(PdfDocument.PageInfo.Builder(W, H, number).create())
            var y = MARGIN
            fun lay(text: String, p: TextPaint, width: Int) = text.ifEmpty { " " }.let {
                StaticLayout.Builder.obtain(it, 0, it.length, p, width).setTextDirection(TextDirectionHeuristics.RTL).build()
            }
            fun place(l: StaticLayout, x: Int, top: Int) {
                page.canvas.save()
                page.canvas.translate(x.toFloat(), top.toFloat())
                l.draw(page.canvas)
                page.canvas.restore()
            }
            /** True when a new page was begun to fit [height]. */
            fun room(height: Int): Boolean {
                if (y + height <= H - MARGIN) return false
                doc.finishPage(page)
                page = doc.startPage(PdfDocument.PageInfo.Builder(W, H, ++number).create())
                y = MARGIN
                return true
            }
            d.summary.lines().forEachIndexed { i, t ->
                val l = lay(t, if (i == 0) title else paint, W - 2 * MARGIN)
                room(l.height)
                place(l, MARGIN, y)
                y += l.height + 4
            }
            for (part in d.parts) {
                fun row(cells: List<String>, head: Boolean) {
                    val lays = cells.mapIndexed { i, c -> lay(c, if (head) bold else paint, part.widths[i] - 8) }
                    val height = lays.maxOf { it.height } + 9
                    if (room(height) && !head) row(part.header, true)
                    if (head) page.canvas.drawRect(MARGIN.toFloat(), y.toFloat(), (W - MARGIN).toFloat(), (y + height).toFloat(), shade)
                    var x = W - MARGIN
                    lays.forEachIndexed { i, l -> x -= part.widths[i]; place(l, x + 4, y + 4) }
                    y += height
                    page.canvas.drawLine(MARGIN.toFloat(), y.toFloat(), (W - MARGIN).toFloat(), y.toFloat(), line)
                }
                // Never a title alone at the foot of a page.
                room(90)
                y += 14
                val l = lay(part.title, TextPaint(bold).apply { textSize = 13f }, W - 2 * MARGIN)
                place(l, MARGIN, y)
                y += l.height + 5
                row(part.header, true)
                part.rows.forEach { row(it, false) }
            }
            doc.finishPage(page)
            file.parentFile?.mkdirs()
            file.outputStream().use(doc::writeTo)
        } finally {
            doc.close()
        }
    }
}
