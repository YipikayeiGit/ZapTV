package com.zap.iptv

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Barra de tiempo que sale abajo mientras avanzas o retrocedes con el mando:
 * por dónde vas (blanco), a dónde vas a saltar (marca naranja) y cuánto dura.
 * La usan los dos reproductores. No coge el foco ni las teclas.
 */
class SeekOverlay(activity: Activity) {
    private val ctx: Context = activity
    private val handler = Handler(Looper.getMainLooper())
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    private val bar = BarView(ctx)
    private val timeNow = text(22f, bold = true)
    private val timeTotal = text(18f, bold = false)
    private val timeLeft = text(16f, bold = false)

    private val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        isFocusable = false
        isClickable = false
        alpha = 0f
        visibility = View.GONE
        val padH = dp(56f).toInt()
        setPadding(padH, dp(36f).toInt(), padH, dp(30f).toInt())
        background = GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(Color.argb(235, 0, 0, 0), Color.argb(150, 0, 0, 0), Color.TRANSPARENT),
        )
        val times = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(timeNow)
            addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
            addView(timeLeft)
            addView(View(ctx), LinearLayout.LayoutParams(dp(24f).toInt(), 1))
            addView(timeTotal)
        }
        addView(times)
        addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(22f).toInt()).apply { topMargin = dp(10f).toInt() })
    }

    init {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        content.addView(
            root,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
        )
    }

    private fun text(sp: Float, bold: Boolean) = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setShadowLayer(4f, 0f, 1f, Color.BLACK)
    }

    private val hide = Runnable {
        root.animate().alpha(0f).setDuration(250).withEndAction { root.visibility = View.GONE }.start()
    }

    /** position: por dónde vas; target: a dónde saltarás; duration: total (0 si no se sabe). */
    fun show(position: Long, target: Long, duration: Long, keepMs: Long = 2_500) {
        if (duration <= 0) return
        bar.set(position, target, duration)
        timeNow.text = clock(target)
        timeTotal.text = clock(duration)
        timeLeft.text = "quedan ${clock((duration - target).coerceAtLeast(0))}"
        handler.removeCallbacks(hide)
        if (root.visibility != View.VISIBLE) {
            root.visibility = View.VISIBLE
            root.animate().alpha(1f).setDuration(150).start()
        } else {
            root.animate().cancel()
            root.alpha = 1f
        }
        handler.postDelayed(hide, keepMs)
    }

    fun dismiss() {
        handler.removeCallbacks(hide)
        root.animate().cancel()
        root.alpha = 0f
        root.visibility = View.GONE
    }

    private fun clock(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private class BarView(ctx: Context) : View(ctx) {
        private var pos = 0f
        private var target = 0f
        private val d = ctx.resources.displayMetrics.density
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(90, 255, 255, 255) }
        private val played = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val jump = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 0xFF, 0x5A, 0x4E) }
        private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF5A4E.toInt() }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * d
        }
        private val r = RectF()

        fun set(position: Long, target: Long, duration: Long) {
            pos = (position.toFloat() / duration).coerceIn(0f, 1f)
            this.target = (target.toFloat() / duration).coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(c: Canvas) {
            val h = 6f * d
            val cy = height / 2f
            val w = width.toFloat()
            val rad = h / 2
            r.set(0f, cy - h / 2, w, cy + h / 2)
            c.drawRoundRect(r, rad, rad, track)
            // Lo ya visto
            r.set(0f, cy - h / 2, w * minOf(pos, target), cy + h / 2)
            c.drawRoundRect(r, rad, rad, played)
            // El tramo que vas a saltar (hacia delante o hacia atrás)
            r.set(w * minOf(pos, target), cy - h / 2, w * maxOf(pos, target), cy + h / 2)
            c.drawRect(r, jump)
            // Por dónde vas ahora: rayita blanca
            val px = w * pos
            c.drawRect(px - 1.5f * d, cy - h, px + 1.5f * d, cy + h, played)
            // A dónde saltas: bola naranja con borde blanco
            val tx = w * target
            c.drawCircle(tx, cy, 8f * d, knob)
            c.drawCircle(tx, cy, 8f * d, ring)
        }
    }
}
