package com.meraj.niceexcel

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.view.Gravity
import java.io.OutputStream
import java.util.Locale

/** Native Android PDF export for Nice Excel worksheets. */
internal object NativePdfExporter {
    private const val PAGE_WIDTH = 842
    private const val PAGE_HEIGHT = 595
    private const val LEFT = 28f
    private const val TOP = 52f
    private const val ROW_HEADER_WIDTH = 42f
    private const val COL_WIDTH = 94f
    private const val COLS_PER_PAGE = 8
    private const val MIN_ROW_HEIGHT = 22f
    private const val CELL_PAD_X = 4f
    private const val CELL_PAD_Y = 4f
    private const val CELL_TEXT_WIDTH = (COL_WIDTH - CELL_PAD_X * 2).toInt()
    private const val TABLE_BOTTOM = PAGE_HEIGHT - 34f
    private const val HEADER_HEIGHT = 22f
    private const val MAX_CELL_LAYOUT_HEIGHT = 420

    private data class PagePlan(val sheet: String, val rows: IntRange, val cols: IntRange)

    fun write(output: OutputStream, sheets: Map<String, out Map<String, String>>, styles: Map<String, out Map<String, CellStyle>>) {
        val document = PdfDocument()
        try {
            val plans = mutableListOf<PagePlan>()
            val addressPattern = Regex("^([A-Z]+)([0-9]+)$", RegexOption.IGNORE_CASE)

            sheets.keys.ifEmpty { listOf("Sheet1") }.forEach { sheetName ->
                val cells = sheets[sheetName].orEmpty()
                var lastRow = 1
                var lastCol = 0
                cells.forEach { (address, value) ->
                    if (value.isBlank()) return@forEach
                    val match = addressPattern.matchEntire(address) ?: return@forEach
                    lastRow = maxOf(lastRow, match.groupValues[2].toIntOrNull() ?: 1)
                    var col = 0
                    match.groupValues[1].uppercase(Locale.ROOT).forEach { col = col * 26 + (it - 'A' + 1) }
                    lastCol = maxOf(lastCol, col - 1)
                }

                (0..lastCol.coerceAtLeast(0) step COLS_PER_PAGE).forEach { colStart ->
                    val cols = colStart..minOf(lastCol, colStart + COLS_PER_PAGE - 1)
                    val rowHeights = (1..lastRow).associateWith { row ->
                        var height = MIN_ROW_HEIGHT
                        cols.forEach { col ->
                            val address = columnName(col) + row
                            val value = cells[address].orEmpty()
                            if (value.isNotEmpty()) {
                                val layout = makeLayout(value, styles[sheetName]?.get(address), CELL_TEXT_WIDTH)
                                height = maxOf(height, (layout.height + CELL_PAD_Y * 2).toFloat())
                            }
                        }
                        height.coerceAtMost(MAX_CELL_LAYOUT_HEIGHT.toFloat() + CELL_PAD_Y * 2)
                    }
                    val available = TABLE_BOTTOM - TOP - HEADER_HEIGHT
                    var start = 1
                    var used = 0f
                    for (row in 1..lastRow) {
                        val h = rowHeights[row] ?: MIN_ROW_HEIGHT
                        if (used > 0f && used + h > available) {
                            plans += PagePlan(sheetName, start..(row - 1), cols)
                            start = row
                            used = 0f
                        }
                        used += h
                    }
                    if (start <= lastRow) plans += PagePlan(sheetName, start..lastRow, cols)
                }
            }

            plans.forEachIndexed { pageIndex, plan ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageIndex + 1).create())
                val canvas = page.canvas
                val cells = sheets[plan.sheet].orEmpty()
                val cellStyles = styles[plan.sheet].orEmpty()
                val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFF17212B.toInt()
                    textSize = 17f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                }
                canvas.drawText(plan.sheet, LEFT, 29f, titlePaint)
                titlePaint.textSize = 8f
                titlePaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                titlePaint.color = 0xFF64748B.toInt()
                canvas.drawText("Nice Excel • ${pageIndex + 1}/${plans.size}", PAGE_WIDTH - 130f, 29f, titlePaint)

                val tableWidth = ROW_HEADER_WIDTH + (plan.cols.last - plan.cols.first + 1).coerceAtLeast(1) * COL_WIDTH
                val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
                val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFCBD5E1.toInt()
                    style = Paint.Style.STROKE
                    strokeWidth = 0.6f
                }
                val headerText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFF17212B.toInt()
                    textSize = 9f
                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                }

                var y = TOP
                fillPaint.color = 0xFFE8EEF5.toInt()
                canvas.drawRect(LEFT, y, LEFT + tableWidth, y + HEADER_HEIGHT, fillPaint)
                fillPaint.color = 0xFFF1F5F9.toInt()
                canvas.drawRect(LEFT, y, LEFT + ROW_HEADER_WIDTH, y + HEADER_HEIGHT, fillPaint)
                canvas.drawText("#", LEFT + 14f, y + 15f, headerText)
                canvas.drawRect(LEFT, y, LEFT + ROW_HEADER_WIDTH, y + HEADER_HEIGHT, borderPaint)
                plan.cols.forEach { col ->
                    val x = LEFT + ROW_HEADER_WIDTH + (col - plan.cols.first) * COL_WIDTH
                    canvas.drawText(columnName(col), x + 5f, y + 15f, headerText)
                    canvas.drawRect(x, y, x + COL_WIDTH, y + HEADER_HEIGHT, borderPaint)
                }
                y += HEADER_HEIGHT

                plan.rows.forEach { row ->
                    var rowHeight = MIN_ROW_HEIGHT
                    val layouts = mutableMapOf<Int, StaticLayout>()
                    plan.cols.forEach { col ->
                        val address = columnName(col) + row
                        val value = cells[address].orEmpty()
                        if (value.isNotEmpty()) {
                            val layout = makeLayout(value, cellStyles[address], CELL_TEXT_WIDTH)
                            layouts[col] = layout
                            rowHeight = maxOf(rowHeight, (layout.height + CELL_PAD_Y * 2).toFloat())
                        }
                    }
                    rowHeight = rowHeight.coerceAtMost(MAX_CELL_LAYOUT_HEIGHT.toFloat() + CELL_PAD_Y * 2)

                    fillPaint.color = 0xFFF1F5F9.toInt()
                    canvas.drawRect(LEFT, y, LEFT + ROW_HEADER_WIDTH, y + rowHeight, fillPaint)
                    canvas.drawText(row.toString(), LEFT + 12f, y + rowHeight / 2f + 3f, headerText)
                    canvas.drawRect(LEFT, y, LEFT + ROW_HEADER_WIDTH, y + rowHeight, borderPaint)

                    plan.cols.forEach { col ->
                        val address = columnName(col) + row
                        val x = LEFT + ROW_HEADER_WIDTH + (col - plan.cols.first) * COL_WIDTH
                        val style = cellStyles[address]
                        fillPaint.color = style?.fillColor ?: android.graphics.Color.WHITE
                        canvas.drawRect(x, y, x + COL_WIDTH, y + rowHeight, fillPaint)
                        val cellBorder = Paint(borderPaint).apply {
                            strokeWidth = when {
                                style?.thickBorder == true -> 1.5f
                                style?.border == true -> 0.9f
                                else -> 0.6f
                            }
                        }
                        canvas.drawRect(x, y, x + COL_WIDTH, y + rowHeight, cellBorder)
                        val layout = layouts[col] ?: return@forEach
                        canvas.save()
                        canvas.clipRect(x + 1f, y + 1f, x + COL_WIDTH - 1f, y + rowHeight - 1f)
                        canvas.translate(x + CELL_PAD_X, y + CELL_PAD_Y)
                        layout.draw(canvas)
                        canvas.restore()
                    }
                    y += rowHeight
                }

                titlePaint.color = 0xFF64748B.toInt()
                titlePaint.textSize = 7f
                canvas.drawText("Rows ${plan.rows.first}–${plan.rows.last} • Columns ${columnName(plan.cols.first)}–${columnName(plan.cols.last)}", LEFT, PAGE_HEIGHT - 14f, titlePaint)
                document.finishPage(page)
            }
            document.writeTo(output)
            output.flush()
        } finally {
            document.close()
        }
    }

    private fun makeLayout(value: String, style: CellStyle?, width: Int): StaticLayout {
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = style?.textColor ?: 0xFF17212B.toInt()
            textSize = (style?.fontSize ?: 9f).coerceIn(7f, 10f)
            val typefaceStyle = (if (style?.bold == true) Typeface.BOLD else Typeface.NORMAL) or
                (if (style?.italic == true) Typeface.ITALIC else Typeface.NORMAL)
            typeface = Typeface.create("sans-serif", typefaceStyle)
            isUnderlineText = style?.underline == true
        }
        val alignment = when (style?.alignment) {
            Gravity.CENTER -> Layout.Alignment.ALIGN_CENTER
            Gravity.CENTER_VERTICAL or Gravity.END -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        val normalized = value.replace("\r\n", "\n").replace('\r', '\n')
        return StaticLayout.Builder.obtain(normalized, 0, normalized.length, textPaint, width)
            .setAlignment(alignment)
            .setLineSpacing(2f, 1.15f)
            .setIncludePad(false)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .build()
    }

    private fun columnName(index: Int): String {
        var n = index + 1
        val result = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            result.append(('A'.code + rem).toChar())
            n = (n - 1) / 26
        }
        return result.reverse().toString()
    }
}
