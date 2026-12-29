package com.cleantv.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.text.TextPaint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils

/** What part of the day the grid shows and which time you're on. Shared by every row. */
class GuideState {
    /** An hour and a half fits across the screen. */
    val span = 90 * 60_000L
    var window = GuideModel.floorHalfHour(System.currentTimeMillis())
    /** 0 = whatever is on now. */
    var cursor = 0L
    val time: Long get() = if (cursor == 0L) System.currentTimeMillis() else cursor
}

/**
 * One channel's programmes, drawn to scale. Drawn by hand rather than built from a view per
 * programme, so scrolling stays smooth on small boxes.
 */
class TimelineView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    var state: GuideState? = null
    /** Null while the guide is still on its way. */
    var cells: List<GuideCell>? = null
        set(v) { field = v; invalidate() }
    /** True while this channel has the focus: the programme you're on is lit up. */
    var active = false
        set(v) {
            if (field == v) return
            field = v
            if (v) light() else { glow = 0f; invalidate() }
        }

    /** How far the light on the chosen programme has come up, 0 to 1. */
    private var glow = 0f
    private var glowAnim: ValueAnimator? = null

    /** The light comes up softly on the programme you've moved to. */
    fun light() {
        glowAnim?.cancel()
        glowAnim = ValueAnimator.ofFloat(0.25f, 1f).apply {
            duration = 180
            interpolator = Motion.settle
            addUpdateListener { glow = if (active) it.animatedValue as Float else 0f; invalidate() }
            start()
        }
    }

    private val gap = Motion.dp(this, 2f).toFloat()
    private val pad = Motion.dp(this, 10f).toFloat()
    private val radius = Motion.dp(this, 4f).toFloat()
    private val block = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint().apply { color = shade(R.color.accent) }
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
    }
    private val onNow = shade(R.color.guide_now)
    private val gone = shade(R.color.guide_gone)
    private val later = shade(R.color.guide_later)
    private val lit = shade(R.color.text)
    private val litText = shade(R.color.bg)
    private val text = shade(R.color.text)
    private val muted = shade(R.color.muted)
    private val faint = shade(R.color.faint)

    /** The name, shortened with an ellipsis only if it doesn't fit. */
    private fun fit(name: String, room: Float): String {
        if (label.measureText(name) <= room) return name
        val n = label.breakText(name, true, room - label.measureText("…"), null)
        return name.take(n).trimEnd() + "…"
    }

    private fun shade(id: Int) = ContextCompat.getColor(context, id)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // The grid may have moved along while this row was off screen.
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val s = state ?: return
        val now = System.currentTimeMillis()
        val scale = width.toFloat() / s.span
        val list = cells
        if (list == null) {
            block.color = later
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, block)
            return
        }
        val nowX = (now - s.window) * scale
        val chosen = if (active) GuideModel.indexAt(list, s.time) else -1
        val baseline = height / 2f - (label.ascent() + label.descent()) / 2f
        for (i in list.indices) {
            val c = list[i]
            if (c.end <= s.window) continue
            if (c.start >= s.window + s.span) break
            val left = maxOf(0f, (c.start - s.window) * scale)
            val right = minOf(width.toFloat(), (c.end - s.window) * scale - gap)
            if (right - left < 1f) continue
            val airing = c.start <= now && c.end > now
            val base = if (airing) onNow else later
            block.color = if (i == chosen) ColorUtils.blendARGB(base, lit, glow) else base
            canvas.drawRoundRect(left, 0f, right, height.toFloat(), radius, radius, block)
            // How much of it has already gone.
            if (airing && i != chosen && nowX > left) {
                block.color = gone
                canvas.drawRoundRect(left, 0f, minOf(nowX, right), height.toFloat(), radius, radius, block)
            }
            // The line for now runs behind the names, so they stay readable.
            if (i != chosen && nowX in left..right) canvas.drawRect(nowX, 0f, nowX + gap, height.toFloat(), line)
            val room = right - left - pad * 2
            if (room < pad * 2) continue
            label.color = when {
                i == chosen -> ColorUtils.blendARGB(text, litText, glow)
                c.programme == null -> faint
                airing -> text
                else -> muted
            }
            // Nothing to say about time that has already passed.
            if (c.programme == null && c.end <= now) continue
            val name = c.programme?.title?.ifBlank { null } ?: "No guide information"
            canvas.drawText(fit(name, room), left + pad, baseline, label)
        }
    }
}

/** The times along the top of the grid, with a marker at the time now. */
class TimeHeaderView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    var state: GuideState? = null

    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.muted)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
    }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.accent) }
    private val arrow = Path()
    private val unit = Motion.dp(this, 5f).toFloat()

    override fun onDraw(canvas: Canvas) {
        val s = state ?: return
        val scale = width.toFloat() / s.span
        val baseline = height / 2f - (label.ascent() + label.descent()) / 2f
        var t = GuideModel.floorHalfHour(s.window)
        while (t < s.window + s.span) {
            canvas.drawText(Epg.time(t), (t - s.window) * scale + unit * 2, baseline, label)
            t += GuideModel.HALF_HOUR
        }
        val x = (System.currentTimeMillis() - s.window) * scale
        if (x < 0 || x >= width) return
        val h = height.toFloat()
        arrow.rewind()
        arrow.moveTo(x - unit, h - unit * 1.3f)
        arrow.lineTo(x + unit, h - unit * 1.3f)
        arrow.lineTo(x, h)
        arrow.close()
        canvas.drawPath(arrow, marker)
    }
}
