package com.example.dynamicisland

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

class IslandService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: IslandService? = null
        private const val AUTO_COLLAPSE_MS = 4000L
    }

    private lateinit var wm: WindowManager
    private lateinit var lp: WindowManager.LayoutParams
    private lateinit var root: FrameLayout
    private lateinit var content: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var playPause: TextView

    private val bg = GradientDrawable()
    private val handler = Handler(Looper.getMainLooper())
    private val collapseRunnable = Runnable { setExpanded(false) }
    private var animator: ValueAnimator? = null

    private var expanded = false
    private var hasContent = false
    private var controller: MediaController? = null

    // Sizes in px. Collapsed size/position get replaced by the real cutout once measured.
    private var collapsedW = 0
    private var collapsedH = 0
    private var expandedW = 0
    private var expandedH = 0
    private var cutoutX = 0 // horizontal offset of the cutout from screen centre

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        val screenW = wm.currentWindowMetrics.bounds.width()
        expandedW = minOf(screenW - dp(24), dp(380))
        expandedH = dp(84)
        collapsedW = dp(120) // fallback if no cutout is reported
        collapsedH = dp(34)

        buildView()

        lp = WindowManager.LayoutParams(
            collapsedW, collapsedH,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(6)
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(root, lp)

        // Once attached, read the real cutout and fit the pill around it.
        root.post {
            val rect = root.rootWindowInsets?.displayCutout?.boundingRectTop
            if (rect != null && !rect.isEmpty) applyCutout(rect, screenW)
        }
    }

    private fun applyCutout(r: Rect, screenW: Int) {
        collapsedW = r.width() + dp(6)
        collapsedH = r.height() + dp(4)
        cutoutX = r.centerX() - screenW / 2
        if (!expanded) {
            lp.width = collapsedW
            lp.height = collapsedH
            lp.x = cutoutX
            lp.y = maxOf(0, r.top - dp(2))
            bg.cornerRadius = collapsedH / 2f
            wm.updateViewLayout(root, lp)
        } else {
            lp.y = maxOf(0, r.top - dp(2))
        }
    }

    private fun buildView() {
        bg.setColor(Color.BLACK)
        bg.cornerRadius = collapsedH / 2f

        titleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleView = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView)
            addView(subtitleView)
        }
        playPause = TextView(this).apply {
            text = "\u23EF"
            textSize = 26f
            setTextColor(Color.WHITE)
            setPadding(dp(12), 0, dp(4), 0)
            setOnClickListener {
                controller?.let { c ->
                    if (c.playbackState?.state == PlaybackState.STATE_PLAYING) {
                        c.transportControls.pause()
                    } else {
                        c.transportControls.play()
                    }
                }
            }
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), 0, dp(18), 0)
            alpha = 0f
            visibility = View.GONE
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(playPause)
        }
        root = FrameLayout(this).apply {
            background = bg
            addView(
                content,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            setOnClickListener {
                if (expanded) setExpanded(false) else if (hasContent) setExpanded(true)
            }
        }
    }

    private fun show(title: CharSequence?, sub: CharSequence?, controls: Boolean) {
        handler.post {
            titleView.text = title ?: ""
            subtitleView.text = sub ?: ""
            subtitleView.visibility = if (sub.isNullOrBlank()) View.GONE else View.VISIBLE
            playPause.visibility = if (controls) View.VISIBLE else View.GONE
            hasContent = true
            setExpanded(true)
        }
    }

    fun showNotification(title: CharSequence?, text: CharSequence?) = show(title, text, false)

    fun showMedia(c: MediaController, title: CharSequence?, artist: CharSequence?) {
        controller = c
        show(title, artist, true)
    }

    private fun setExpanded(target: Boolean) {
        handler.removeCallbacks(collapseRunnable)
        if (target == expanded) {
            if (target) handler.postDelayed(collapseRunnable, AUTO_COLLAPSE_MS)
            return
        }
        expanded = target

        val w0 = lp.width
        val h0 = lp.height
        val x0 = lp.x
        val r0 = bg.cornerRadius
        val w1 = if (target) expandedW else collapsedW
        val h1 = if (target) expandedH else collapsedH
        val x1 = if (target) 0 else cutoutX
        val r1 = if (target) dp(32).toFloat() else collapsedH / 2f

        animator?.cancel()
        if (target) content.visibility = View.VISIBLE

        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (target) 450L else 300L
            interpolator = if (target) OvershootInterpolator(0.8f) else DecelerateInterpolator()
            addUpdateListener { a ->
                val p = a.animatedValue as Float
                lp.width = (w0 + (w1 - w0) * p).toInt()
                lp.height = (h0 + (h1 - h0) * p).toInt()
                lp.x = (x0 + (x1 - x0) * p).toInt()
                bg.cornerRadius = (r0 + (r1 - r0) * p).coerceAtLeast(0f)
                val f = a.animatedFraction.coerceIn(0f, 1f)
                content.alpha = if (target) f else 1f - f
                if (root.isAttachedToWindow) wm.updateViewLayout(root, lp)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!expanded) content.visibility = View.GONE
                }
            })
            start()
        }

        if (target) handler.postDelayed(collapseRunnable, AUTO_COLLAPSE_MS)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        handler.removeCallbacksAndMessages(null)
        animator?.cancel()
        if (::root.isInitialized && root.isAttachedToWindow) wm.removeView(root)
        return super.onUnbind(intent)
    }
}
