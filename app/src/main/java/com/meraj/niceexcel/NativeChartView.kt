package com.meraj.niceexcel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.max

/** Lightweight native column chart preview for a two-column worksheet range. */
internal class NativeChartView(
    context: Context,
    private val labels: List<String>,
    private val values: List<Double>,
    private val chartTitle: String
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawColor(0xFFFFFFFF.toInt())
        paint.color = 0xFF17212B.toInt()
        paint.textSize = 17f
        paint.typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
        canvas.drawText(chartTitle, 20f, 28f, paint)

        val left = 46f
        val right = w - 18f
        val top = 52f
        val bottom = h - 42f
        paint.color = 0xFFCBD5E1.toInt()
        paint.strokeWidth = 1f
        canvas.drawLine(left, top, left, bottom, paint)
        canvas.drawLine(left, bottom, right, bottom, paint)
        if (values.isEmpty()) return

        val maxValue = max(1.0, values.maxOf { kotlin.math.abs(it) })
        val slot = (right - left) / values.size.coerceAtLeast(1)
        values.forEachIndexed { index, value ->
            val barHeight = ((bottom - top - 12f) * (kotlin.math.abs(value) / maxValue)).toFloat()
            val x = left + slot * index + slot * 0.18f
            val rect = RectF(x, bottom - barHeight, x + slot * 0.64f, bottom)
            paint.color = 0xFF16845B.toInt()
            canvas.drawRoundRect(rect, 5f, 5f, paint)
            paint.color = 0xFF17212B.toInt()
            paint.textSize = 10f
            val number = if (value % 1.0 == 0.0) value.toLong().toString() else String.format(java.util.Locale.US, "%.2f", value)
            canvas.drawText(number, x, (rect.top - 5f).coerceAtLeast(top + 10f), paint)
            paint.color = 0xFF475569.toInt()
            val label = labels.getOrNull(index).orEmpty().take(9)
            canvas.drawText(label, x, bottom + 17f, paint)
        }
    }
}
