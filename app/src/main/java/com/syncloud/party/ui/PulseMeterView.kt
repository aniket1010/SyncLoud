package com.syncloud.party.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min
import kotlin.math.sin

/**
 * Custom concentric soundwave visualizer ring that responds smoothly to live audio RMS
 * levels and flashes coral-amber on Sync Pulse clicks.
 */
class PulseMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var level = 0f
    private var flashAlpha = 0f
    private var phase = 0f

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()

    fun setAudioLevel(value: Float) {
        val target = value.coerceIn(0f, 1f)
        level = level * 0.55f + target * 0.45f
        phase += 0.25f
        invalidate()
    }

    fun triggerPulseFlash() {
        flashAlpha = 1f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxR = min(cx, cy) - 10f
        if (maxR <= 16f) return

        val density = resources.displayMetrics.density
        ringPaint.strokeWidth = 2.2f * density

        val isFlashing = flashAlpha > 0.05f
        val baseR = maxR * 0.52f
        val r1 = baseR + maxR * 0.22f * level
        val r2 = baseR + maxR * 0.40f * level

        // Outer ambient pulse ring
        ringPaint.color = if (isFlashing) {
            argb((90 + 150 * flashAlpha).toInt(), 255, 107, 74)
        } else {
            argb((55 + 140 * level).toInt(), 0, 229, 255)
        }
        canvas.drawCircle(cx, cy, r2, ringPaint)

        // Middle energy ring
        ringPaint.color = if (isFlashing) {
            argb((120 + 135 * flashAlpha).toInt(), 255, 107, 74)
        } else {
            argb((95 + 140 * level).toInt(), 0, 229, 255)
        }
        canvas.drawCircle(cx, cy, r1, ringPaint)

        // Dark studio core circle
        corePaint.color = argb(255, 16, 26, 40)
        canvas.drawCircle(cx, cy, baseR, corePaint)

        // Crisp border around core
        ringPaint.strokeWidth = 2.8f * density
        ringPaint.color = if (isFlashing) {
            argb(255, 255, 107, 74)
        } else {
            argb(255, 0, 229, 255)
        }
        canvas.drawCircle(cx, cy, baseR, ringPaint)

        // 5-bar animated equalizer inside the core
        val bars = 5
        val barW = 5.5f * density
        val gap = 6.5f * density
        val totalW = bars * barW + (bars - 1) * gap
        val startX = cx - totalW / 2f
        val weights = floatArrayOf(0.55f, 0.85f, 1.0f, 0.80f, 0.50f)

        barPaint.color = if (isFlashing) {
            argb(255, 255, 107, 74)
        } else {
            argb(255, 0, 229, 255)
        }

        for (i in 0 until bars) {
            val wobble = 0.14f + 0.12f * ((sin((phase + i * 0.9f).toDouble()).toFloat() + 1f) / 2f)
            val normH = (wobble + level * 0.82f * weights[i] + flashAlpha * 0.5f).coerceIn(0.14f, 0.92f)
            val h = baseR * 1.1f * normH
            val left = startX + i * (barW + gap)
            rect.set(left, cy - h / 2f, left + barW, cy + h / 2f)
            canvas.drawRoundRect(rect, barW / 2f, barW / 2f, barPaint)
        }

        if (flashAlpha > 0.01f) {
            flashAlpha *= 0.82f
            postInvalidateDelayed(16L)
        }
    }

    private fun argb(a: Int, r: Int, g: Int, b: Int): Int {
        return ((a.coerceIn(0, 255)) shl 24) or (r shl 16) or (g shl 8) or b
    }
}
