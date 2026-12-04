package com.example.dynamicisland

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.PendingIntent
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.math.abs

class IslandService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: IslandService? = null

        @Volatile
        var hotspotStatus = "unknown"

        // Island modes
        private const val IDLE = 0      // plain pill hugging the camera
        private const val COMPACT = 1   // one activity shown as a small pill
        private const val EXPANDED = 2  // one activity shown as a full card

        // Activities, in swipe order
        private const val A_MUSIC = 0
        private const val A_NOTIF = 1
        private const val A_HOT = 2

        private const val DEMO_MUSIC = 1
        private const val DEMO_NOTIF = 2
        private const val DEMO_HOT = 4

        private const val MEDIA_HOLD_MS = 6000L
        private const val OTHER_HOLD_MS = 5000L
        private const val NOTIF_LIFETIME_MS = 40_000L
        private const val PAUSE_GRACE_MS = 60_000L
        private val HOT_COLOR = Color.rgb(90, 230, 150)
    }

    private class NotifEntry(
        val key: String,
        val title: CharSequence?,
        val text: CharSequence?,
        val icon: Drawable?,
        val intent: PendingIntent?,
        val time: Long
    )

    private lateinit var wm: WindowManager
    private lateinit var lp: WindowManager.LayoutParams
    private lateinit var root: SwipeFrame
    private lateinit var allLayers: Array<View> // 0..2 compact (by activity), 3..5 cards (by activity)
    private lateinit var dots: DotsView

    // compact views
    private lateinit var compactArt: ImageView
    private lateinit var eq: EqView
    private lateinit var cNotifIcon: ImageView
    private lateinit var cNotifCount: TextView
    private lateinit var cHot: HotspotView
    private lateinit var cHotText: TextView

    // music card
    private lateinit var mediaLayer: LinearLayout
    private lateinit var mediaArt: ImageView
    private lateinit var mediaTitle: TextView
    private lateinit var mediaArtist: TextView
    private lateinit var seekRow: LinearLayout
    private lateinit var seek: SeekView
    private lateinit var timeNow: TextView
    private lateinit var timeTotal: TextView
    private lateinit var btnPrev: IconView
    private lateinit var btnPlay: IconView
    private lateinit var btnNext: IconView

    // notification card
    private lateinit var notifLayer: LinearLayout
    private lateinit var nIcon: ImageView
    private lateinit var nTitle: TextView
    private lateinit var nText: TextView
    private lateinit var nMore: TextView

    // hotspot card
    private lateinit var hotLayer: LinearLayout
    private lateinit var hTitle: TextView
    private lateinit var hSub: TextView

    private val bg = GradientDrawable()
    private val handler = Handler(Looper.getMainLooper())
    private var animator: ValueAnimator? = null
    private val blurOf = FloatArray(6)

    // state
    private var mode = IDLE
    private var cur = A_MUSIC
    private var active: List<Int> = emptyList()
    private var popup = false
    private var returnAct = -1
    private var demo = 0

    // music
    private var controller: MediaController? = null
    private var hasMedia = false
    private var lastPlayingAt = 0L
    private var durationMs = 0L
    private var shownKey: String? = null
    private var artKey: String? = null

    // notifications
    private val notifs = ArrayList<NotifEntry>()

    // hotspot
    private var hotspotOn = false
    private var hotspotSince = 0L
    private var hotspotClients = 0

    // geometry
    private var screenW = 0
    private var cutoutFound = false
    private var baseW = 0
    private var baseH = 0
    private var baseX = 0
    private var baseY = 0
    private var collapsedW = 0
    private var collapsedH = 0
    private var cutoutX = 0
    private var topY = 0
    private var expandedW = 0

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------- runnables

    private val collapseRunnable = Runnable {
        val back = if (popup && returnAct in active) returnAct else cur
        popup = false
        returnAct = -1
        go(restMode(), back, 0)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (mode != EXPANDED) return
            when (cur) {
                A_MUSIC -> updateProgress()
                A_HOT -> bindHotspot()
            }
            handler.postDelayed(this, if (cur == A_MUSIC) 300L else 1000L)
        }
    }

    private val prune = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val removed = notifs.removeAll { now - it.time > NOTIF_LIFETIME_MS }
            if (removed) {
                bindNotif()
                sync(false)
            }
            if (notifs.isNotEmpty()) handler.postDelayed(this, 5000L)
        }
    }

    private val recheck = Runnable { sync(false) }

    private val demoEnd = Runnable {
        demo = 0
        bindNotif()
        sync(false)
    }

    private val hotspotPoll = object : Runnable {
        override fun run() {
            val iface = detectHotspot()
            val on = iface != null
            hotspotStatus = if (on) "on ($iface)" else "off"
            hotspotClients = if (iface != null) countClients(iface) else 0
            if (on != hotspotOn) {
                hotspotOn = on
                if (on) hotspotSince = SystemClock.elapsedRealtime()
                bindHotspot()
                sync(false)
                if (on) popUp(A_HOT)
            }
            handler.postDelayed(this, 3000L)
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        screenW = wm.currentWindowMetrics.bounds.width()
        expandedW = minOf(screenW - dp(24), dp(380))

        val rect = detectCutout()
        cutoutFound = rect != null
        setBase(rect)
        computeCollapsed()
        buildView()

        lp = WindowManager.LayoutParams(
            targetW(IDLE), targetH(IDLE, cur),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = cutoutX
            y = topY
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(root, lp)

        root.post {
            if (!cutoutFound) {
                val screenH = wm.currentWindowMetrics.bounds.height()
                val r = root.rootWindowInsets?.displayCutout?.boundingRects
                    ?.firstOrNull { !it.isEmpty && it.top < screenH / 4 }
                if (r != null) {
                    cutoutFound = true
                    setBase(r)
                    applyCollapsed()
                }
            }
        }

        attachController(IslandNotificationListener.controller)
        handler.post(hotspotPoll)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    // The cutout sits on the side in landscape, so just hide the island there.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::root.isInitialized) {
            root.visibility =
                if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) View.GONE else View.VISIBLE
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        handler.removeCallbacksAndMessages(null)
        animator?.cancel()
        controller?.unregisterCallback(mediaCb)
        if (::root.isInitialized && root.isAttachedToWindow) wm.removeView(root)
        return super.onUnbind(intent)
    }

    // ---------------------------------------------------------------- geometry

    private fun detectCutout(): Rect? {
        val dm = getSystemService(DisplayManager::class.java)
        val cutout = dm.getDisplay(Display.DEFAULT_DISPLAY)?.cutout ?: return null
        val screenH = wm.currentWindowMetrics.bounds.height()
        return cutout.boundingRects.firstOrNull { !it.isEmpty && it.top < screenH / 4 }
    }

    private fun setBase(r: Rect?) {
        if (r != null) {
            baseW = r.width() + dp(6)
            baseH = r.height() + dp(4)
            baseX = r.centerX() - screenW / 2
            baseY = maxOf(0, r.top - dp(2))
        } else {
            baseW = dp(120)
            baseH = dp(34)
            baseX = 0
            baseY = dp(6)
        }
    }

    private fun computeCollapsed() {
        val p = getSharedPreferences("island", MODE_PRIVATE)
        collapsedW = (baseW + dp(p.getInt("w", 0))).coerceAtLeast(dp(20))
        collapsedH = (baseH + dp(p.getInt("h", 0))).coerceAtLeast(dp(10))
        cutoutX = baseX + dp(p.getInt("x", 0))
        topY = (baseY + dp(p.getInt("y", 0))).coerceAtLeast(0)
    }

    private fun targetW(m: Int) = when (m) {
        IDLE -> collapsedW
        COMPACT -> collapsedW + dp(88)
        else -> expandedW
    }

    private fun targetH(m: Int, a: Int) = when {
        m != EXPANDED -> collapsedH
        a == A_MUSIC -> collapsedH + dp(184)
        a == A_NOTIF -> collapsedH + dp(100)
        else -> collapsedH + dp(92)
    }

    private fun targetX(m: Int) = if (m == EXPANDED) 0 else cutoutX

    private fun targetR(m: Int, a: Int) = when {
        m != EXPANDED -> collapsedH / 2f
        a == A_MUSIC -> dp(36).toFloat()
        else -> dp(30).toFloat()
    }

    private fun layerIndex(m: Int, a: Int) = when (m) {
        COMPACT -> a
        EXPANDED -> 3 + a
        else -> -1
    }

    private fun applyPaddings() {
        val top = collapsedH + dp(4)
        for (l in arrayOf(mediaLayer, notifLayer, hotLayer)) l.setPadding(dp(22), top, dp(22), dp(20))
    }

    private fun snapGeometry() {
        lp.width = targetW(mode)
        lp.height = targetH(mode, cur)
        lp.x = targetX(mode)
        lp.y = topY
        bg.cornerRadius = targetR(mode, cur)
        if (root.isAttachedToWindow) wm.updateViewLayout(root, lp)
    }

    private fun applyCollapsed() {
        computeCollapsed()
        applyPaddings()
        snapGeometry()
    }

    /** Called by the settings screen when a slider moves. */
    fun reloadCalibration() {
        handler.post { if (::root.isInitialized) applyCollapsed() }
    }

    /** While the settings screen is open the pill is red so you can line it up. */
    fun setPreview(on: Boolean) {
        handler.post { bg.setColor(if (on) Color.RED else Color.BLACK) }
    }

    // ---------------------------------------------------------------- views

    private fun marqueeText(size: Float, color: Int, bold: Boolean) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.MARQUEE
        marqueeRepeatLimit = -1
        isSelected = true
    }

    private fun smallText() = TextView(this).apply {
        textSize = 11f
        setTextColor(Color.LTGRAY)
    }

    private fun roundedImage(radiusDp: Int) = ImageView(this).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        roundCorners(dp(radiusDp).toFloat())
    }

    private fun wing(left: View, lw: Int, lh: Int, right: View, rw: Int, rh: Int) = FrameLayout(this).apply {
        alpha = 0f
        visibility = View.GONE
        addView(
            left,
            FrameLayout.LayoutParams(lw, lh, Gravity.START or Gravity.CENTER_VERTICAL)
                .apply { marginStart = dp(11) }
        )
        addView(
            right,
            FrameLayout.LayoutParams(rw, rh, Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { marginEnd = dp(12) }
        )
    }

    private fun card(horizontal: Boolean) = LinearLayout(this).apply {
        orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (horizontal) gravity = Gravity.CENTER_VERTICAL
        alpha = 0f
        visibility = View.GONE
    }

    private fun buildView() {
        bg.setColor(Color.BLACK)
        bg.cornerRadius = collapsedH / 2f
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val artSize = minOf(dp(22), collapsedH - dp(6)).coerceAtLeast(dp(12))

        // ---------- compact: music
        compactArt = roundedImage(6).apply { setBackgroundColor(Color.DKGRAY) }
        eq = EqView(this)
        val eqH = minOf(dp(14), collapsedH - dp(8)).coerceAtLeast(dp(8))
        val cMusic = wing(compactArt, artSize, artSize, eq, dp(20), eqH)

        // ---------- compact: notifications
        cNotifIcon = roundedImage(6).apply { setBackgroundColor(Color.DKGRAY) }
        cNotifCount = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
        }
        val cNotif = wing(cNotifIcon, artSize, artSize, cNotifCount, wrap, wrap)

        // ---------- compact: hotspot
        cHot = HotspotView(this).apply { color = HOT_COLOR }
        cHotText = TextView(this).apply {
            textSize = 11f
            setTextColor(HOT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
        }
        val cHotLayer = wing(cHot, artSize, artSize, cHotText, wrap, wrap)

        // ---------- card: music
        mediaArt = roundedImage(12).apply { setBackgroundColor(Color.DKGRAY) }
        mediaTitle = marqueeText(16f, Color.WHITE, true)
        mediaArtist = marqueeText(13f, Color.LTGRAY, false)
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(mediaTitle)
            addView(mediaArtist)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(mediaArt, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(14) })
            addView(textCol, LinearLayout.LayoutParams(0, wrap, 1f))
            setOnClickListener { openMediaApp() }
        }

        timeNow = smallText()
        timeTotal = smallText().apply { gravity = Gravity.END }
        seek = SeekView(this).apply {
            onScrub = { f ->
                if (durationMs > 0) timeNow.text = fmt((f * durationMs).toLong())
                scheduleCollapse()
            }
            onSeek = { f ->
                controller?.transportControls?.seekTo((f * durationMs).toLong())
                scheduleCollapse()
            }
        }
        seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(timeNow, LinearLayout.LayoutParams(dp(38), wrap))
            addView(seek, LinearLayout.LayoutParams(0, dp(24), 1f))
            addView(timeTotal, LinearLayout.LayoutParams(dp(38), wrap))
        }

        btnPrev = IconView(this).apply {
            type = IconView.Type.PREV
            setOnClickListener {
                controller?.transportControls?.skipToPrevious()
                scheduleCollapse()
            }
        }
        btnPlay = IconView(this).apply {
            type = IconView.Type.PLAY
            circle = true
            setOnClickListener { togglePlay() }
        }
        btnNext = IconView(this).apply {
            type = IconView.Type.NEXT
            setOnClickListener {
                controller?.transportControls?.skipToNext()
                scheduleCollapse()
            }
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(btnPrev, LinearLayout.LayoutParams(dp(52), dp(52)))
            addView(btnPlay, LinearLayout.LayoutParams(dp(56), dp(56)).apply {
                marginStart = dp(18)
                marginEnd = dp(18)
            })
            addView(btnNext, LinearLayout.LayoutParams(dp(52), dp(52)))
        }
        mediaLayer = card(false).apply {
            addView(header)
            addView(seekRow, LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(10) })
            addView(controls, LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(2) })
        }

        // ---------- card: notifications
        nIcon = roundedImage(10)
        nTitle = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        nText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.LTGRAY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        nMore = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.GRAY)
        }
        val nCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(nTitle)
            addView(nText)
            addView(nMore, LinearLayout.LayoutParams(wrap, wrap).apply { topMargin = dp(2) })
        }
        notifLayer = card(true).apply {
            addView(nIcon, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(14) })
            addView(nCol, LinearLayout.LayoutParams(0, wrap, 1f))
            setOnClickListener { openNotification() }
        }

        // ---------- card: hotspot
        val hIcon = HotspotView(this).apply { color = HOT_COLOR }
        hTitle = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            text = "Hotspot on"
        }
        hSub = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.LTGRAY)
        }
        val hCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(hTitle)
            addView(hSub)
        }
        hotLayer = card(true).apply {
            addView(hIcon, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(14) })
            addView(hCol, LinearLayout.LayoutParams(0, wrap, 1f))
            setOnClickListener { openTethering() }
        }

        // ---------- page dots
        dots = DotsView(this).apply { alpha = 0f }

        allLayers = arrayOf(cMusic, cNotif, cHotLayer, mediaLayer, notifLayer, hotLayer)

        root = SwipeFrame(this).apply {
            background = bg
            for (l in allLayers) addView(l, FrameLayout.LayoutParams(match, match))
            addView(
                dots,
                FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                    .apply { bottomMargin = dp(7) }
            )
            setOnClickListener { onTap() }
            onDrag = { dx -> dragBy(dx) }
            onRelease = { dx, vx -> finishDrag(dx, vx) }
            onVertical = { up -> onVertical(up) }
            onPress = { down -> pressFeedback(down) }
        }
        applyPaddings()
    }

    // ---------------------------------------------------------------- gestures

    private fun pressFeedback(down: Boolean) {
        val s = if (down && mode != IDLE) 0.97f else 1f
        root.animate().cancel()
        root.animate().scaleX(s).scaleY(s)
            .setDuration(if (down) 120L else 260L)
            .setInterpolator(OvershootInterpolator(2f))
            .start()
    }

    private fun layerFor(m: Int, a: Int): View? {
        val i = layerIndex(m, a)
        return if (i >= 0) allLayers[i] else null
    }

    private fun onTap() {
        popup = false
        when (mode) {
            COMPACT -> go(EXPANDED, cur, 0)
            EXPANDED -> go(restMode(), cur, 0)
        }
    }

    private fun onVertical(up: Boolean) {
        popup = false
        if (!up && mode == COMPACT) go(EXPANDED, cur, 0)
        else if (up && mode == EXPANDED) go(restMode(), cur, 0)
    }

    private fun dragBy(dx: Float) {
        if (mode == IDLE || animator?.isRunning == true) return
        val l = layerFor(mode, cur) ?: return
        handler.removeCallbacks(collapseRunnable)
        if (active.size > 1) {
            l.translationX = dx * 0.6f
            l.alpha = (1f - abs(dx) / dp(240)).coerceIn(0.35f, 1f)
        } else {
            l.translationX = dx * 0.2f
        }
    }

    private fun finishDrag(dx: Float, vx: Float) {
        val l = layerFor(mode, cur)
        val flick = abs(vx) > dp(450)
        val far = abs(dx) > dp(56)
        if (mode != IDLE && active.size > 1 && (far || (flick && abs(dx) > dp(12)))) {
            val d = if (flick) vx else dx
            val dir = if (d < 0) 1 else -1 // swipe left -> next card
            val next = active.indexOf(cur) + dir
            if (next in active.indices) {
                popup = false
                root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                go(mode, active[next], dir)
                return
            }
        }
        if (l != null) {
            l.animate().translationX(0f).alpha(1f)
                .setDuration(380L)
                .setInterpolator(OvershootInterpolator(2.2f))
                .start()
        }
        scheduleCollapse()
    }

    // ---------------------------------------------------------------- state machine

    private fun presence(a: Int): Boolean = when (a) {
        A_MUSIC -> (demo and DEMO_MUSIC) != 0 ||
            (hasMedia && (isPlaying() || SystemClock.elapsedRealtime() - lastPlayingAt < PAUSE_GRACE_MS))
        A_NOTIF -> (demo and DEMO_NOTIF) != 0 || notifs.isNotEmpty()
        else -> (demo and DEMO_HOT) != 0 || hotspotOn
    }

    private fun computeActive() = listOf(A_MUSIC, A_NOTIF, A_HOT).filter { presence(it) }

    private fun restMode() = if (active.isEmpty()) IDLE else COMPACT

    /** Re-evaluates which activities exist and moves the island if needed. */
    private fun sync(quiet: Boolean) {
        active = computeActive()
        if (!::root.isInitialized) return
        updateDots()
        if (quiet) return
        if (active.isEmpty()) {
            if (mode != IDLE) go(IDLE, cur, 0)
            return
        }
        if (mode == IDLE) {
            if (cur !in active) cur = active[0]
            go(COMPACT, cur, 0)
            return
        }
        if (cur !in active) {
            val n = active.firstOrNull { it > cur } ?: active.last()
            go(mode, n, if (n > cur) 1 else -1)
        }
    }

    /** Briefly opens an activity's card, then falls back to what was showing before. */
    private fun popUp(a: Int) {
        sync(true)
        if (a !in active) return
        if (!(mode == EXPANDED && popup)) returnAct = if (mode == IDLE) -1 else cur
        popup = true
        val dir = if (cur in active && active.indexOf(a) < active.indexOf(cur)) -1 else 1
        go(EXPANDED, a, dir)
    }

    private fun scheduleCollapse() {
        handler.removeCallbacks(collapseRunnable)
        if (mode == EXPANDED) {
            handler.postDelayed(collapseRunnable, if (cur == A_MUSIC) MEDIA_HOLD_MS else OTHER_HOLD_MS)
        }
    }

    private fun updateDots() {
        dots.set(active.size, active.indexOf(cur).coerceAtLeast(0))
        dots.animate().alpha(if (mode == EXPANDED && active.size > 1) 1f else 0f).setDuration(200L).start()
    }

    private fun setBlur(i: Int, v: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val value = if (v < 0.5f) 0f else v
        if (blurOf[i] == value) return
        blurOf[i] = value
        allLayers[i].setRenderEffect(
            if (value > 0f) RenderEffect.createBlurEffect(value, value, Shader.TileMode.CLAMP) else null
        )
    }

    private fun finishLayers(t: Int) {
        for (i in 0..5) {
            val l = allLayers[i]
            l.translationX = 0f
            l.scaleX = 1f
            l.scaleY = 1f
            setBlur(i, 0f)
            if (i == t) {
                l.visibility = View.VISIBLE
                l.alpha = 1f
            } else {
                l.visibility = View.GONE
                l.alpha = 0f
            }
        }
        snapGeometry()
    }

    /** The one place the island changes shape: morphs size, slides/fades/blurs the layers. */
    private fun go(newMode: Int, newAct: Int, dir: Int) {
        handler.removeCallbacks(collapseRunnable)
        val oldMode = mode
        val oldAct = cur
        if (newMode == oldMode && (newMode == IDLE || newAct == oldAct)) {
            scheduleCollapse()
            return
        }
        mode = newMode
        if (newMode != IDLE) cur = newAct

        val w0 = lp.width
        val h0 = lp.height
        val x0 = lp.x
        val r0 = bg.cornerRadius
        val w1 = targetW(mode)
        val h1 = targetH(mode, cur)
        val x1 = targetX(mode)
        val r1 = targetR(mode, cur)
        val growing = (w1 + h1) > (w0 + h0)
        val t = layerIndex(mode, cur)
        val shift = dp(48).toFloat()

        val a0 = FloatArray(6)
        val a1 = FloatArray(6)
        val tx0 = FloatArray(6)
        val tx1 = FloatArray(6)
        val s0 = FloatArray(6)
        val s1 = FloatArray(6)
        val b0 = FloatArray(6)
        val b1 = FloatArray(6)
        for (i in 0..5) {
            val l = allLayers[i]
            val visible = l.visibility == View.VISIBLE
            if (i == t) {
                a0[i] = if (visible) l.alpha else 0f
                tx0[i] = if (visible) l.translationX else dir * shift
                s0[i] = if (visible) l.scaleX else 0.88f
                b0[i] = if (visible) blurOf[i] else 18f
                a1[i] = 1f; tx1[i] = 0f; s1[i] = 1f; b1[i] = 0f
            } else if (visible) {
                a0[i] = l.alpha
                tx0[i] = l.translationX
                s0[i] = l.scaleX
                b0[i] = blurOf[i]
                a1[i] = 0f; tx1[i] = -dir * shift; s1[i] = 0.94f; b1[i] = 18f
            }
        }

        val wSpring = if (growing) Spring(0.62f, 14f) else Spring(0.85f, 14f)
        val hSpring = if (growing) Spring(0.55f, 11f) else Spring(0.85f, 12f)

        animator?.cancel()
        if (t >= 0) allLayers[t].visibility = View.VISIBLE
        updateEq()
        updateDots()
        if (mode == EXPANDED) startTick()

        var cancelled = false
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (growing) 800L else 600L
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                val f = a.animatedFraction
                val pw = wSpring.at(f)
                val ph = hSpring.at(f)
                lp.width = (w0 + (w1 - w0) * pw).toInt().coerceAtLeast(dp(20))
                lp.height = (h0 + (h1 - h0) * ph).toInt().coerceAtLeast(dp(10))
                lp.x = (x0 + (x1 - x0) * pw).toInt()
                bg.cornerRadius = (r0 + (r1 - r0) * ph).coerceAtLeast(0f)
                for (i in 0..5) {
                    if (a0[i] == 0f && a1[i] == 0f) continue
                    val k = when {
                        a1[i] > a0[i] -> (f - 0.2f) / 0.55f
                        a1[i] < a0[i] -> f / 0.3f
                        else -> 1f
                    }
                    val q = k.coerceIn(0f, 1f)
                    val l = allLayers[i]
                    l.alpha = a0[i] + (a1[i] - a0[i]) * q
                    l.translationX = tx0[i] + (tx1[i] - tx0[i]) * pw
                    val sc = s0[i] + (s1[i] - s0[i]) * pw
                    l.scaleX = sc
                    l.scaleY = sc
                    setBlur(i, b0[i] + (b1[i] - b0[i]) * q)
                }
                if (root.isAttachedToWindow) wm.updateViewLayout(root, lp)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    finishLayers(layerIndex(mode, cur))
                    if (mode == COMPACT && cur == A_NOTIF) wiggle()
                }
            })
            start()
        }
        scheduleCollapse()
    }

    private fun updateEq() {
        eq.running = isPlaying()
    }

    private fun wiggle() {
        ObjectAnimator.ofFloat(cNotifIcon, View.ROTATION, 0f, -20f, 16f, -10f, 6f, 0f).apply {
            duration = 600L
            startDelay = 120L
            start()
        }
    }

    private fun pop(v: View) {
        v.animate().cancel()
        v.scaleX = 0.7f
        v.scaleY = 0.7f
        v.animate().scaleX(1f).scaleY(1f).setDuration(380L)
            .setInterpolator(OvershootInterpolator(3f)).start()
    }

    private fun startTick() {
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    // ---------------------------------------------------------------- notifications

    fun showNotification(title: CharSequence?, text: CharSequence?) =
        postNotification("test", title, text, null, null)

    fun postNotification(
        key: String,
        title: CharSequence?,
        text: CharSequence?,
        icon: Drawable?,
        intent: PendingIntent?
    ) {
        handler.post {
            notifs.removeAll { it.key == key }
            notifs.add(0, NotifEntry(key, title, text, icon, intent, SystemClock.elapsedRealtime()))
            while (notifs.size > 5) notifs.removeAt(notifs.size - 1)
            bindNotif()
            handler.removeCallbacks(prune)
            handler.postDelayed(prune, 5000L)
            popUp(A_NOTIF)
        }
    }

    fun removeNotification(key: String) {
        handler.post {
            if (notifs.removeAll { it.key == key }) {
                bindNotif()
                sync(false)
            }
        }
    }

    private fun bindNotif() {
        if (!::root.isInitialized) return
        val e = notifs.firstOrNull()
        if (e != null) {
            nTitle.text = e.title ?: ""
            nText.text = e.text ?: ""
            nText.visibility = if (e.text.isNullOrBlank()) View.GONE else View.VISIBLE
            nMore.text = if (notifs.size > 1) "+${notifs.size - 1} more" else ""
            nMore.visibility = if (notifs.size > 1) View.VISIBLE else View.GONE
            nIcon.setImageDrawable(e.icon)
            cNotifIcon.setImageDrawable(e.icon?.constantState?.newDrawable(resources)?.mutate() ?: e.icon)
            cNotifCount.text = notifs.size.toString()
        } else if ((demo and DEMO_NOTIF) != 0) {
            nTitle.text = "Messages"
            nText.text = "Hey! This is a sample notification."
            nText.visibility = View.VISIBLE
            nMore.visibility = View.GONE
            nIcon.setImageDrawable(null)
            cNotifIcon.setImageDrawable(null)
            cNotifCount.text = "1"
        }
    }

    private fun openNotification() {
        try {
            notifs.firstOrNull()?.intent?.send()
        } catch (_: Exception) {
        }
        popup = false
        go(restMode(), cur, 0)
    }

    // ---------------------------------------------------------------- hotspot

    private fun detectHotspot(): String? {
        return try {
            val all = NetworkInterface.getNetworkInterfaces() ?: return null
            for (ni in all) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name
                val v4 = ni.interfaceAddresses.map { it.address }.filterIsInstance<Inet4Address>()
                if (v4.isEmpty()) continue
                val tetherName = n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap") ||
                    n.startsWith("rndis") || n.startsWith("bt-pan")
                // Some phones run the hotspot on a second wifi interface whose address ends in .1
                val secondWifi = n.startsWith("wlan") && n != "wlan0" &&
                    v4.any { (it.address.last().toInt() and 0xFF) == 1 }
                if (tetherName || secondWifi) return n
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** Best-effort count of connected devices. Newer Android blocks this, in which case it stays 0. */
    private fun countClients(iface: String): Int {
        return try {
            File("/proc/net/arp").readLines().drop(1).count { line ->
                val p = line.trim().split(Regex("\\s+"))
                p.size >= 6 && p[5] == iface && p[2] == "0x2"
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun bindHotspot() {
        if (!::root.isInitialized) return
        val since = if (hotspotOn) hotspotSince else hotspotSince
        val elapsed = (SystemClock.elapsedRealtime() - since).coerceAtLeast(0L)
        val time = fmt(elapsed)
        hSub.text = if (hotspotClients > 0) {
            "$hotspotClients device${if (hotspotClients > 1) "s" else ""} \u00B7 $time"
        } else {
            "Active for $time"
        }
        cHotText.text = if (hotspotClients > 0) hotspotClients.toString() else "ON"
    }

    private fun openTethering() {
        try {
            startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
        popup = false
        go(restMode(), cur, 0)
    }

    // ---------------------------------------------------------------- demos

    fun demoMedia() = demoShow(DEMO_MUSIC, A_MUSIC)
    fun demoHotspot() = demoShow(DEMO_HOT, A_HOT)
    fun demoAll() = demoShow(DEMO_MUSIC or DEMO_NOTIF or DEMO_HOT, A_MUSIC)

    private fun demoShow(bits: Int, first: Int) {
        handler.post {
            demo = demo or bits
            if ((bits and DEMO_MUSIC) != 0 && !hasMedia) {
                mediaTitle.text = "Your song title goes here"
                mediaArtist.text = "Artist name"
                timeNow.text = "1:24"
                timeTotal.text = "3:25"
                seek.progress = 0.41f
                seekRow.visibility = View.VISIBLE
                btnPlay.type = IconView.Type.PAUSE
            }
            if ((bits and DEMO_HOT) != 0 && !hotspotOn) {
                hotspotSince = SystemClock.elapsedRealtime() - 754_000L
                bindHotspot()
            }
            bindNotif()
            popUp(first)
            handler.removeCallbacks(demoEnd)
            handler.postDelayed(demoEnd, 25_000L)
        }
    }

    // ---------------------------------------------------------------- media

    private val mediaCb = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = refreshMedia(true)
        override fun onPlaybackStateChanged(state: PlaybackState?) = onPlayStateChanged()
        override fun onSessionDestroyed() = attachController(null)
    }

    fun attachController(c: MediaController?) {
        handler.post {
            if (c?.sessionToken == controller?.sessionToken) return@post
            controller?.unregisterCallback(mediaCb)
            controller = c
            shownKey = null
            c?.registerCallback(mediaCb, handler)
            refreshMedia(true)
        }
    }

    private fun isPlaying() = controller?.playbackState?.state == PlaybackState.STATE_PLAYING

    private fun refreshMedia(announce: Boolean) {
        val c = controller
        val meta = c?.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
        if (c == null || meta == null || title.isNullOrBlank()) {
            hasMedia = false
            sync(false)
            return
        }
        val artist = meta.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: ""
        hasMedia = true
        IslandNotificationListener.lastTitle = title
        mediaTitle.text = title
        mediaArtist.text = artist
        durationMs = meta.getLong(MediaMetadata.METADATA_KEY_DURATION)

        val key = "$title|$artist"
        loadArt(meta, key)
        refreshPlayUi()

        if (announce && key != shownKey) {
            shownKey = key
            pop(mediaArt)
            popUp(A_MUSIC)
        } else {
            sync(false)
        }
    }

    private fun onPlayStateChanged() {
        refreshPlayUi()
        if (hasMedia) sync(false)
    }

    private fun refreshPlayUi() {
        val playing = isPlaying()
        if (playing) {
            lastPlayingAt = SystemClock.elapsedRealtime()
        } else {
            handler.removeCallbacks(recheck)
            handler.postDelayed(recheck, PAUSE_GRACE_MS + 1000L)
        }
        val newType = if (playing) IconView.Type.PAUSE else IconView.Type.PLAY
        if (btnPlay.type != newType) {
            btnPlay.type = newType
            pop(btnPlay)
        }
        updateEq()
        if (mode == EXPANDED && cur == A_MUSIC) startTick()
    }

    private fun togglePlay() {
        controller?.let { c ->
            if (isPlaying()) c.transportControls.pause() else c.transportControls.play()
        }
        scheduleCollapse()
    }

    private fun openMediaApp() {
        try {
            controller?.sessionActivity?.send()
        } catch (_: Exception) {
        }
        popup = false
        go(restMode(), cur, 0)
    }

    private fun currentPositionMs(): Long {
        val ps = controller?.playbackState ?: return 0L
        var pos = ps.position
        if (ps.state == PlaybackState.STATE_PLAYING) {
            pos += ((SystemClock.elapsedRealtime() - ps.lastPositionUpdateTime) * ps.playbackSpeed).toLong()
        }
        return pos.coerceAtLeast(0L)
    }

    private fun updateProgress() {
        if (controller == null) return
        val has = durationMs > 0
        seekRow.visibility = if (has) View.VISIBLE else View.INVISIBLE
        if (!has || seek.dragging) return
        val pos = currentPositionMs().coerceIn(0L, durationMs)
        seek.progress = pos.toFloat() / durationMs
        timeNow.text = fmt(pos)
        timeTotal.text = fmt(durationMs)
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    // ---------------------------------------------------------------- album art

    private fun loadArt(meta: MediaMetadata, key: String) {
        if (key != artKey) {
            artKey = key
            setArt(null) // new track: clear the old cover first
        }
        val bmp = meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (bmp != null) {
            setArt(bmp)
            return
        }
        val uriStr = listOf(
            MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
            MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI
        ).firstNotNullOfOrNull { meta.getString(it) } ?: return
        val uri = Uri.parse(uriStr)
        if (uri.scheme != "content" && uri.scheme != "file") return
        Thread {
            try {
                val b = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                if (b != null) handler.post { if (artKey == key) setArt(b) }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun setArt(b: Bitmap?) {
        compactArt.setImageBitmap(b)
        mediaArt.setImageBitmap(b)
        val accent = if (b != null) accentFrom(b) else Color.WHITE
        eq.color = accent
        seek.accent = accent
    }

    /** Averages the cover and boosts it into a bright accent colour. */
    private fun accentFrom(b: Bitmap): Int {
        return try {
            val s = Bitmap.createScaledBitmap(b, 8, 8, true)
            var r = 0L
            var g = 0L
            var bl = 0L
            for (x in 0 until 8) for (y in 0 until 8) {
                val p = s.getPixel(x, y)
                r += Color.red(p)
                g += Color.green(p)
                bl += Color.blue(p)
            }
            val hsv = FloatArray(3)
            Color.RGBToHSV((r / 64).toInt(), (g / 64).toInt(), (bl / 64).toInt(), hsv)
            if (hsv[1] > 0.15f) hsv[1] = hsv[1].coerceIn(0.5f, 0.95f)
            hsv[2] = maxOf(hsv[2], 0.85f)
            Color.HSVToColor(hsv)
        } catch (_: Exception) {
            Color.WHITE
        }
    }
}
