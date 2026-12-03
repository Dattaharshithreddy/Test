package com.harshith.netra

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View

/** Draws the composition grid and the tap-to-focus ring over the preview. */
class OverlayView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var grid = false
        set(v) {
            field = v
            invalidate()
        }
    private var fx = -1f
    private var fy = -1f
    private var focusAt = 0L
    private val d = resources.displayMetrics.density
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF
        strokeWidth = d
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD54F.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * d
    }

    fun showFocus(x: Float, y: Float) {
        fx = x
        fy = y
        focusAt = SystemClock.elapsedRealtime()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        if (grid) {
            val w = width.toFloat()
            val h = height.toFloat()
            c.drawLine(w / 3, 0f, w / 3, h, gridPaint)
            c.drawLine(2 * w / 3, 0f, 2 * w / 3, h, gridPaint)
            c.drawLine(0f, h / 3, w, h / 3, gridPaint)
            c.drawLine(0f, 2 * h / 3, w, 2 * h / 3, gridPaint)
        }
        val age = SystemClock.elapsedRealtime() - focusAt
        if (fx >= 0 && age < 1600) {
            val t = (age / 250f).coerceAtMost(1f)
            val r = (46f - 14f * t) * d
            ringPaint.alpha = if (age > 1200) (255 * (1600 - age) / 400).toInt() else 255
            c.drawCircle(fx, fy, r, ringPaint)
            postInvalidateOnAnimation()
        }
    }
}
