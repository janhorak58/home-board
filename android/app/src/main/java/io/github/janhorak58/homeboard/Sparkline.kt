package io.github.janhorak58.homeboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/** Draws the 24 hour temperature line for the Room widget. Gaps in the data stay gaps. */
object Sparkline {
    fun render(ctx: Context, h: History, widthPx: Int, heightPx: Int): Bitmap? {
        val n = h.t.size
        if (n < 2 || widthPx < 16 || heightPx < 8) return null
        val (lo, hi) = WidgetMath.sparkRange(h.temperature, h.target) ?: return null

        val d = ctx.resources.displayMetrics.density
        val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val padX = 3f * d
        val stripH = 3f * d
        val padTop = 4f * d
        val plotBottom = heightPx - stripH - 3f * d
        val plotH = plotBottom - padTop
        fun x(i: Float) = padX + (widthPx - 2 * padX) * i / (n - 1)
        fun y(v: Double) = padTop + (plotH * (1 - (v - lo) / (hi - lo))).toFloat()

        // Same meaning as in the web chart. Fixed colors that read on both the light and the dark card. The bitmap cannot follow the launcher dark mode.
        val temp = 0xFFF0752E.toInt()
        val target = 0xFF4F8FDB.toInt()

        // Heating strip along the bottom.
        val strip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (temp and 0x00FFFFFF) or (0x80 shl 24) }
        for (i in 0 until n) {
            val v = h.heating[i] ?: continue
            if (v < 0.5) continue
            canvas.drawRect(RectF(x(i - 0.5f).coerceAtLeast(0f), heightPx - stripH, x(i + 0.5f).coerceAtMost(widthPx.toFloat()), heightPx.toFloat()), strip)
        }

        // Target: dashed line.
        val dashed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * d
            color = target
            pathEffect = DashPathEffect(floatArrayOf(4f * d, 4f * d), 0f)
        }
        drawSeries(canvas, h.target, ::x, ::y, dashed, dashed.color, 0f)

        // Temperature.
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * d
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = temp
        }
        drawSeries(canvas, h.temperature, ::x, ::y, line, temp, 1.4f * d)

        // Dot on the newest value.
        val last = h.temperature.indexOfLast { it != null }
        if (last >= 0) {
            val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = temp }
            canvas.drawCircle(x(last.toFloat()), y(h.temperature[last]!!), 3f * d, dot)
        }
        return bmp
    }

    private fun drawSeries(
        canvas: Canvas,
        values: List<Double?>,
        x: (Float) -> Float,
        y: (Double) -> Float,
        paint: Paint,
        dotColor: Int,
        dotRadius: Float,
    ) {
        val path = Path()
        var run = 0
        var lastX = 0f
        var lastY = 0f
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dotColor }
        fun flush() {
            if (run == 1 && dotRadius > 0f) canvas.drawCircle(lastX, lastY, dotRadius, dot)
            if (run >= 2) canvas.drawPath(path, paint)
            path.reset()
            run = 0
        }
        for (i in values.indices) {
            val v = values[i]
            if (v == null) {
                flush()
                continue
            }
            lastX = x(i.toFloat())
            lastY = y(v)
            if (run == 0) path.moveTo(lastX, lastY) else path.lineTo(lastX, lastY)
            run++
        }
        flush()
    }
}
