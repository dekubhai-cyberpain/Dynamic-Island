package com.example.dynamicisland

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

fun View.roundCorners(radius: Float) {
    clipToOutline = true
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }
}

/** Prev / next / play / pause icons drawn by hand, so no image files are needed. */
class IconView(ctx: Context) : View(ctx) {
    enum class Type { PLAY, PAUSE, NEXT, PREV }

    var type = Type.PLAY
        set(v) {
            field = v
            invalidate()
        }

    /** White filled circle with a dark icon (used for the main play/pause button). */
    var circle = false
        set(v) {
            field = v
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    init {
        isClickable = true
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val m = min(w, h)
        if (circle) {
            paint.color = Color.WHITE
            c.drawCircle(w / 2f, h / 2f, m / 2f, paint)
        }
        paint.color = if (circle) Color.BLACK else Color.WHITE
        val s = if (circle) m * 0.42f else m * 0.5f
        val l = (w - s) / 2f
        val t = (h - s) / 2f
        fun x(u: Float) = l + s * u
        fun y(v: Float) = t + s * v
        when (type) {
            Type.PLAY -> {
                path.reset()
                path.moveTo(x(0.12f), y(0f))
                path.lineTo(x(0.12f), y(1f))
                path.lineTo(x(0.96f), y(0.5f))
                path.close()
                c.drawPath(path, paint)
            }
            Type.PAUSE -> {
                val r = s * 0.1f
                c.drawRoundRect(x(0.12f), y(0f), x(0.38f), y(1f), r, r, paint)
                c.drawRoundRect(x(0.62f), y(0f), x(0.88f), y(1f), r, r, paint)
            }
            Type.NEXT -> {
                path.reset()
                path.moveTo(x(0f), y(0f))
                path.lineTo(x(0f), y(1f))
                path.lineTo(x(0.72f), y(0.5f))
                path.close()
                c.drawPath(path, paint)
                c.drawRoundRect(x(0.84f), y(0f), x(1f), y(1f), s * 0.06f, s * 0.06f, paint)
            }
            Type.PREV -> {
                path.reset()
                path.moveTo(x(1f), y(0f))
                path.lineTo(x(1f), y(1f))
                path.lineTo(x(0.28f), y(0.5f))
                path.close()
                c.drawPath(path, paint)
                c.drawRoundRect(x(0f), y(0f), x(0.16f), y(1f), s * 0.06f, s * 0.06f, paint)
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> animate().scaleX(0.85f).scaleY(0.85f).setDuration(80).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }
        return super.onTouchEvent(e)
    }
}

/** Little animated equaliser bars for the compact music state. */
class EqView(ctx: Context) : View(ctx) {
    var running = false
        set(v) {
            field = v
            invalidate()
        }

    var color = Color.WHITE
        set(v) {
            field = v
            paint.color = v
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val phases = floatArrayOf(0f, 1.7f, 3.1f, 4.4f)
    private val speeds = floatArrayOf(5.2f, 7.1f, 4.3f, 6.2f)

    override fun onDraw(c: Canvas) {
        val n = 4
        val gap = width * 0.14f
        val barW = (width - gap * (n - 1)) / n
        val t = SystemClock.uptimeMillis() / 1000f
        for (i in 0 until n) {
            val f = if (running) 0.25f + 0.75f * (0.5f + 0.5f * sin(t * speeds[i] + phases[i])) else 0.25f
            val bh = height * f
            val left = i * (barW + gap)
            val top = (height - bh) / 2f
            c.drawRoundRect(left, top, left + barW, top + bh, barW / 2f, barW / 2f, paint)
        }
        if (running) postInvalidateOnAnimation()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && running) postInvalidateOnAnimation()
    }
}

/** Draggable progress bar with an animated live audio waveform on the played track. */
class SeekView(ctx: Context) : View(ctx) {
    var progress = 0f
        set(v) {
            field = v.coerceIn(0f, 1f)
            invalidate()
        }

    var accent = Color.WHITE
        set(v) {
            field = v
            invalidate()
        }

    var playing = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    var dragging = false
        private set

    var onScrub: ((Float) -> Unit)? = null
    var onSeek: ((Float) -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wavePath = Path()
    private val d = resources.displayMetrics.density
    private var waveAmpScale = 0f

    override fun onDraw(c: Canvas) {
        val th = (if (dragging) 4.5f else 3.2f) * d
        val cy = height / 2f
        val pad = 8f * d
        val left = pad
        val right = width - pad
        if (right <= left) return

        val x = left + (right - left) * progress

        // Smoothly damp or grow waveform amplitude when pausing/playing
        val targetAmp = if (playing) 1f else 0f
        waveAmpScale += (targetAmp - waveAmpScale) * 0.18f
        if (abs(targetAmp - waveAmpScale) < 0.01f) waveAmpScale = targetAmp

        // Unplayed track ahead of playhead
        trackPaint.strokeWidth = th
        trackPaint.color = Color.argb(65, 255, 255, 255)
        if (x < right) {
            c.drawLine(x, cy, right, cy, trackPaint)
        }

        // Played portion: animated dual-harmonic waveform when active, flat line when paused
        wavePaint.strokeWidth = th
        wavePaint.color = accent
        if (x > left) {
            if (waveAmpScale > 0.02f) {
                val maxAmp = (if (dragging) 5.2f else 3.8f) * d * waveAmpScale
                val t = SystemClock.uptimeMillis() / 1000f
                val step = 2f * d
                wavePath.reset()
                var px = left
                var first = true
                while (px <= x) {
                    val distFromEnds = min(px - left, x - px)
                    val edgeTaper = (distFromEnds / (10f * d)).coerceIn(0f, 1f)
                    val w1 = sin((px / (7.5f * d)) - t * 6.5f)
                    val w2 = 0.45f * sin((px / (3.8f * d)) + t * 4.2f)
                    val py = cy + (w1 + w2) * 0.7f * maxAmp * edgeTaper
                    if (first) {
                        wavePath.moveTo(px, py)
                        first = false
                    } else {
                        wavePath.lineTo(px, py)
                    }
                    px += step
                }
                wavePath.lineTo(x, cy)
                c.drawPath(wavePath, wavePaint)
            } else {
                c.drawLine(left, cy, x, cy, wavePaint)
            }
        }

        // Playhead thumb pill/dot with subtle glow
        val thumbR = (if (dragging) 6.5f else 4.2f) * d
        dotPaint.color = Color.argb(65, Color.red(accent), Color.green(accent), Color.blue(accent))
        c.drawCircle(x, cy, thumbR + 2.5f * d, dotPaint)
        dotPaint.color = Color.WHITE
        c.drawCircle(x, cy, thumbR, dotPaint)

        if (playing || abs(targetAmp - waveAmpScale) > 0.01f) {
            postInvalidateOnAnimation()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && playing) postInvalidateOnAnimation()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val pad = 8f * d
        val frac = ((e.x - pad) / (width - 2 * pad)).coerceIn(0f, 1f)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                progress = frac
                onScrub?.invoke(frac)
            }
            MotionEvent.ACTION_MOVE -> {
                progress = frac
                onScrub?.invoke(frac)
            }
            MotionEvent.ACTION_UP -> {
                dragging = false
                progress = frac
                onSeek?.invoke(frac)
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                invalidate()
            }
        }
        return true
    }
}

/** Damped spring curve (0..1, overshoots) used for the bouncy morphing. */
class Spring(private val zeta: Float, private val omega: Float) {
    fun at(f: Float): Float {
        if (f >= 1f) return 1f
        if (f <= 0f) return 0f
        val t = f
        val wd = omega * sqrt(1f - zeta * zeta)
        val e = exp(-zeta * omega * t)
        return 1f - e * (cos(wd * t) + (zeta * omega / wd) * sin(wd * t))
    }
}

/** Radiating hotspot icon: a dot with ripples that expand and fade. */
class HotspotView(ctx: Context) : View(ctx) {
    var color = Color.rgb(90, 230, 150)
        set(v) {
            field = v
            invalidate()
        }

    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val m = min(width, height).toFloat()
        val t = (SystemClock.uptimeMillis() % 1800L) / 1800f
        dot.color = color
        c.drawCircle(cx, cy, m * 0.12f, dot)
        ring.strokeWidth = m * 0.07f
        for (k in 0 until 3) {
            val ph = (t + k / 3f) % 1f
            ring.color = color
            ring.alpha = ((1f - ph) * 255).toInt()
            c.drawCircle(cx, cy, m * (0.2f + 0.28f * ph), ring)
        }
        postInvalidateOnAnimation()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) postInvalidateOnAnimation()
    }
}

/** Crisp Bluetooth rune icon drawn by hand inside a circular badge or standalone. */
class BluetoothView(ctx: Context) : View(ctx) {
    var color = Color.rgb(75, 165, 255)
        set(v) {
            field = v
            invalidate()
        }

    var badge = false
        set(v) {
            field = v
            invalidate()
        }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val m = min(w, h)
        if (badge) {
            bgPaint.color = Color.argb(45, Color.red(color), Color.green(color), Color.blue(color))
            c.drawCircle(w / 2f, h / 2f, m / 2f, bgPaint)
        }
        val s = if (badge) m * 0.56f else m * 0.78f
        val cx = w / 2f
        val cy = h / 2f
        val halfH = s * 0.46f
        val halfW = s * 0.28f
        linePaint.color = color
        linePaint.strokeWidth = (s * 0.11f).coerceAtLeast(2f)

        path.reset()
        path.moveTo(cx - halfW, cy - halfH * 0.45f)
        path.lineTo(cx + halfW, cy + halfH * 0.45f)
        path.lineTo(cx, cy + halfH)
        path.lineTo(cx, cy - halfH)
        path.lineTo(cx + halfW, cy - halfH * 0.45f)
        path.lineTo(cx - halfW, cy + halfH * 0.45f)
        c.drawPath(path, linePaint)
    }
}

/** Page dots shown under an expanded card when there is more than one card. */
class DotsView(ctx: Context) : View(ctx) {
    private var count = 0
    private var index = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val d = resources.displayMetrics.density

    fun set(count: Int, index: Int) {
        if (this.count == count && this.index == index) return
        val relayout = this.count != count
        this.count = count
        this.index = index
        if (relayout) requestLayout()
        invalidate()
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = if (count == 0) 1f else (count - 1) * 9f * d + 11f * d
        setMeasuredDimension(w.toInt().coerceAtLeast(1), (5f * d).toInt())
    }

    override fun onDraw(c: Canvas) {
        var x = 0f
        for (i in 0 until count) {
            val on = i == index
            val w = if (on) 11f * d else 5f * d
            paint.color = if (on) Color.WHITE else Color.argb(90, 255, 255, 255)
            c.drawRoundRect(x, 0f, x + w, 5f * d, 2.5f * d, 2.5f * d, paint)
            x += w + 4f * d
        }
    }
}

/**
 * Root container. Detects horizontal swipes (switch card), vertical swipes (expand / collapse),
 * taps, long-presses (quick-launch dock), and press feedback.
 */
class SwipeFrame(ctx: Context) : FrameLayout(ctx) {
    var onDrag: ((Float) -> Unit)? = null
    var onRelease: ((Float, Float) -> Unit)? = null
    var onVertical: ((Boolean) -> Unit)? = null
    var onPress: ((Boolean) -> Unit)? = null
    var onLongPress: (() -> Unit)? = null

    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private var downX = 0f
    private var downY = 0f
    private var axis = 0 // 0 = undecided, 1 = horizontal, 2 = vertical
    private var longPressed = false
    private var tracker: VelocityTracker? = null

    private val longPressRunnable = Runnable {
        if (axis == 0 && !longPressed) {
            longPressed = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onPress?.invoke(false)
            onLongPress?.invoke()
        }
    }

    private fun cancelLongPressTimer() {
        removeCallbacks(longPressRunnable)
    }

    private fun begin(e: MotionEvent) {
        downX = e.x
        downY = e.y
        axis = 0
        longPressed = false
        tracker?.recycle()
        tracker = VelocityTracker.obtain().also { it.addMovement(e) }
        cancelLongPressTimer()
        postDelayed(longPressRunnable, longPressTimeout)
    }

    private fun decide(e: MotionEvent) {
        val dx = e.x - downX
        val dy = e.y - downY
        if (abs(dx) > slop && abs(dx) > abs(dy)) {
            axis = 1
            cancelLongPressTimer()
        } else if (abs(dy) > slop && abs(dy) > abs(dx)) {
            axis = 2
            cancelLongPressTimer()
        }
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> begin(e)
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(e)
                if (axis == 0) decide(e)
                if (axis != 0) return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> cancelLongPressTimer()
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                begin(e)
                onPress?.invoke(true)
            }
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(e)
                if (axis == 0) decide(e)
                if (axis == 1 && !longPressed) onDrag?.invoke(e.x - downX)
            }
            MotionEvent.ACTION_UP -> {
                cancelLongPressTimer()
                tracker?.addMovement(e)
                tracker?.computeCurrentVelocity(1000)
                val vx = tracker?.xVelocity ?: 0f
                val dx = e.x - downX
                val dy = e.y - downY
                onPress?.invoke(false)
                if (!longPressed) {
                    when (axis) {
                        1 -> onRelease?.invoke(dx, vx)
                        2 -> if (abs(dy) > slop * 2) onVertical?.invoke(dy < 0)
                        else -> performClick()
                    }
                }
                axis = 0
                longPressed = false
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelLongPressTimer()
                onPress?.invoke(false)
                if (axis == 1 && !longPressed) onRelease?.invoke(0f, 0f)
                axis = 0
                longPressed = false
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/** Circular progress ring used for timers. */
class RingView(ctx: Context) : View(ctx) {
    var progress = 1f
        set(v) {
            field = v.coerceIn(0f, 1f)
            invalidate()
        }

    var color = Color.rgb(255, 170, 60)
        set(v) {
            field = v
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rect = android.graphics.RectF()

    override fun onDraw(c: Canvas) {
        val m = min(width, height).toFloat()
        val sw = m * 0.14f
        paint.strokeWidth = sw
        val cx = width / 2f
        val cy = height / 2f
        val r = m / 2f - sw / 2f
        rect.set(cx - r, cy - r, cx + r, cy + r)
        paint.color = Color.argb(60, 255, 255, 255)
        c.drawCircle(cx, cy, r, paint)
        paint.color = color
        c.drawArc(rect, -90f, 360f * progress, false, paint)
    }
}

/** Little battery icon with a charge level and an optional lightning bolt. */
class BatteryView(ctx: Context) : View(ctx) {
    var level = 0
        set(v) {
            field = v.coerceIn(0, 100)
            invalidate()
        }

    var charging = false
        set(v) {
            field = v
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val left = w * 0.06f
        val right = w * 0.88f
        val top = h * 0.2f
        val bottom = h * 0.8f
        val radius = (bottom - top) * 0.28f
        val stroke = (bottom - top) * 0.09f

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.color = Color.argb(200, 255, 255, 255)
        c.drawRoundRect(left, top, right, bottom, radius, radius, paint)

        paint.style = Paint.Style.FILL
        c.drawRoundRect(right + stroke, h * 0.4f, w * 0.97f, h * 0.6f, stroke, stroke, paint)

        val fillColor = when {
            level <= 15 -> Color.rgb(235, 80, 80)
            level <= 30 -> Color.rgb(255, 190, 60)
            else -> Color.rgb(90, 230, 120)
        }
        paint.color = fillColor
        val pad = stroke * 1.8f
        val fillRight = left + pad + (right - left - pad * 2) * (level / 100f)
        c.drawRoundRect(
            left + pad,
            top + pad,
            fillRight.coerceAtLeast(left + pad + 1f),
            bottom - pad,
            radius * 0.5f,
            radius * 0.5f,
            paint
        )

        if (charging) {
            val bw = right - left
            val bh = bottom - top
            fun x(u: Float) = left + bw * u
            fun y(v: Float) = top + bh * v
            path.reset()
            path.moveTo(x(0.56f), y(0.08f))
            path.lineTo(x(0.34f), y(0.56f))
            path.lineTo(x(0.5f), y(0.56f))
            path.lineTo(x(0.44f), y(0.94f))
            path.lineTo(x(0.68f), y(0.4f))
            path.lineTo(x(0.52f), y(0.4f))
            path.close()
            paint.color = Color.WHITE
            c.drawPath(path, paint)
        }
    }
}
