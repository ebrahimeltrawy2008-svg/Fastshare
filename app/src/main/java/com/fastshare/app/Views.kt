package com.fastshare.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import com.google.android.material.R as MR
import com.google.android.material.color.MaterialColors

/** Pulsing rings: calm when idle, expanding waves while searching / waiting, steady glow when connected. */
class RadarView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    enum class State { IDLE, SEARCHING, CONNECTED }

    var state: State = State.IDLE
        set(v) {
            field = v
            invalidate()
        }

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private fun color(attr: Int, fallback: Int) = MaterialColors.getColor(this, attr, fallback)

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(width, height) / 2f
        val primary = color(MR.attr.colorPrimary, 0xFF0B5FD6.toInt())
        val onContainer = color(MR.attr.colorOnPrimaryContainer, primary)
        val t = (SystemClock.uptimeMillis() % 2400) / 2400f

        when (state) {
            State.SEARCHING -> {
                for (i in 0 until 3) {
                    val p = (t + i / 3f) % 1f
                    ring.strokeWidth = 3f * resources.displayMetrics.density
                    ring.color = ColorUtils.setAlphaComponent(onContainer, ((1f - p) * 140).toInt())
                    canvas.drawCircle(cx, cy, maxR * (0.35f + 0.65f * p), ring)
                }
                postInvalidateOnAnimation()
            }
            State.CONNECTED -> {
                val pulse = 0.5f + 0.5f * Math.sin(t * 2 * Math.PI).toFloat()
                fill.color = ColorUtils.setAlphaComponent(onContainer, (30 + 25 * pulse).toInt())
                canvas.drawCircle(cx, cy, maxR * 0.92f, fill)
                fill.color = ColorUtils.setAlphaComponent(onContainer, 40)
                canvas.drawCircle(cx, cy, maxR * 0.66f, fill)
                postInvalidateOnAnimation()
            }
            State.IDLE -> {
                fill.color = ColorUtils.setAlphaComponent(onContainer, 26)
                canvas.drawCircle(cx, cy, maxR * 0.9f, fill)
                fill.color = ColorUtils.setAlphaComponent(onContainer, 34)
                canvas.drawCircle(cx, cy, maxR * 0.64f, fill)
            }
        }
        // centre disc
        fill.color = primary
        canvas.drawCircle(cx, cy, maxR * 0.34f, fill)
        // bolt
        val s = maxR * 0.34f
        val path = Path().apply {
            moveTo(cx + s * 0.12f, cy - s * 0.62f)
            lineTo(cx - s * 0.38f, cy + s * 0.08f)
            lineTo(cx - s * 0.02f, cy + s * 0.08f)
            lineTo(cx - s * 0.12f, cy + s * 0.62f)
            lineTo(cx + s * 0.38f, cy - s * 0.08f)
            lineTo(cx + s * 0.02f, cy - s * 0.08f)
            close()
        }
        fill.color = color(MR.attr.colorOnPrimary, 0xFFFFFFFF.toInt())
        canvas.drawPath(path, fill)
    }
}

/** Live speed graph: the last ~60 samples, drawn as a filled line. */
class SpeedGraphView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private val samples = FloatArray(60)
    private var count = 0
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val area = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    fun push(bytesPerSec: Long) {
        if (count < samples.size) {
            samples[count++] = bytesPerSec.toFloat()
        } else {
            System.arraycopy(samples, 1, samples, 0, samples.size - 1)
            samples[samples.size - 1] = bytesPerSec.toFloat()
        }
        invalidate()
    }

    fun reset() {
        count = 0
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val primary = MaterialColors.getColor(this, MR.attr.colorPrimary, 0xFF0B5FD6.toInt())
        val outline = MaterialColors.getColor(this, MR.attr.colorOutlineVariant, 0x33888888)
        val w = width.toFloat()
        val h = height.toFloat() - 2 * d
        grid.color = outline
        grid.strokeWidth = d
        for (i in 1..3) canvas.drawLine(0f, h * i / 4f, w, h * i / 4f, grid)
        if (count < 2) return
        var max = 1f
        for (i in 0 until count) if (samples[i] > max) max = samples[i]
        max *= 1.15f
        val stepX = w / (samples.size - 1)
        val startX = w - stepX * (count - 1)
        val path = Path()
        for (i in 0 until count) {
            val x = startX + stepX * i
            val y = h - (samples[i] / max) * h
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        val fillPath = Path(path).apply {
            lineTo(w, h)
            lineTo(startX, h)
            close()
        }
        area.color = ColorUtils.setAlphaComponent(primary, 48)
        canvas.drawPath(fillPath, area)
        line.color = primary
        line.strokeWidth = 2.5f * d
        canvas.drawPath(path, line)
    }
}
