package com.astralis.xcore.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Static, on-demand sparkline View (zero continuous animations / zero idle redraws).
 */
class SparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var values: LongArray = LongArray(20)
    private var strokeColor: Int = Color.parseColor("#67E8F9")

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val linePath = Path()
    private val fillPath = Path()

    fun setSeries(samples: List<Long>, colorHex: String) {
        strokeColor = Color.parseColor(colorHex)
        linePaint.color = strokeColor
        values = if (samples.size >= 2) samples.takeLast(20).toLongArray() else LongArray(20)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || values.size < 2) return

        val maxVal = maxOf(1024L, values.maxOrNull() ?: 1024L).toFloat()
        linePath.reset()
        fillPath.reset()

        for (i in values.indices) {
            val x = i.toFloat() / (values.size - 1) * w
            val y = h - 4f - (values[i].toFloat() / maxVal) * (h - 10f)
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, h)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo(w, h)
        fillPath.close()

        val topColor = Color.argb(80, Color.red(strokeColor), Color.green(strokeColor), Color.blue(strokeColor))
        val botColor = Color.argb(5, Color.red(strokeColor), Color.green(strokeColor), Color.blue(strokeColor))
        fillPaint.shader = LinearGradient(0f, 0f, 0f, h, topColor, botColor, Shader.TileMode.CLAMP)
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)
    }
}
