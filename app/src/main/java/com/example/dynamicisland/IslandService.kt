package com.example.dynamicisland

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

class IslandService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: IslandService? = null

        // Island states
        private const val IDLE = 0     // plain pill hugging the camera
        private const val COMPACT = 1  // music playing: art on the left, equaliser on the right
        private const val MEDIA = 2    // full music card
        private const val NOTIF = 3    // notification card

        private const val MEDIA_HOLD_MS = 6000L
        private const val NOTIF_HOLD_MS = 4000L
    }

    private lateinit var wm: WindowManager
    private lateinit var lp: WindowManager.LayoutParams
    private lateinit var root: FrameLayout
    private lateinit var compactLayer: FrameLayout
    private lateinit var compactArt: ImageView
    private lateinit var eq: EqView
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
    private lateinit var notifLayer: LinearLayout
    private lateinit var notifIcon: ImageView
    private lateinit var notifTitle: TextView
    private lateinit var notifText: TextView

    private val bg = GradientDrawable()
    private val handler = Handler(Looper.getMainLooper())
    private val collapseRunnable = Runnable { setState(restState()) }
    private val tick = object : Runnable {
        override fun run() {
            updateProgress()
            if (state == MEDIA && isPlaying()) handler.postDelayed(this, 300)
        }
    }
    private var animator: ValueAnimator? = null

    private var state = IDLE
    private var controller: MediaController? = null
    private var hasMedia = false
    private var durationMs = 0L
    private var shownKey: String? = null
    private var artKey: String? = null

    private var screenW = 0
    private var cutoutFound = false

    // Auto-detected values (px) before the user's manual adjustments.
    private var baseW = 0
    private var baseH = 0
    private var baseX = 0
    private var baseY = 0

    // Final values (px) after adjustments.
    private var collapsedW = 0
    private var collapsedH = 0
    private var cutoutX = 0
    private var topY = 0
    private var expandedW = 0

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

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
            targetW(IDLE), targetH(IDLE),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = cutoutX
            y = topY
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(root, lp)

        // Second attempt at finding the cutout, using the overlay window's own insets.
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

    private fun targetW(s: Int) = when (s) {
        IDLE -> collapsedW
        COMPACT -> collapsedW + dp(88)
        else -> expandedW
    }

    private fun targetH(s: Int) = when (s) {
        MEDIA -> collapsedH + dp(176)
        NOTIF -> collapsedH + dp(84)
        else -> collapsedH
    }

    private fun targetX(s: Int) = if (s == MEDIA || s == NOTIF) 0 else cutoutX

    private fun targetR(s: Int) = when (s) {
        MEDIA -> dp(36).toFloat()
        NOTIF -> dp(30).toFloat()
        else -> collapsedH / 2f
    }

    private fun applyPaddings() {
        val top = collapsedH + dp(4)
        mediaLayer.setPadding(dp(22), top, dp(22), dp(14))
        notifLayer.setPadding(dp(22), top, dp(22), dp(14))
    }

    private fun snapGeometry() {
        lp.width = targetW(state)
        lp.height = targetH(state)
        lp.x = targetX(state)
        lp.y = topY
        bg.cornerRadius = targetR(state)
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
        isSelected = true // keeps the long-title scrolling going without focus
    }

    private fun smallText() = TextView(this).apply {
        textSize = 11f
        setTextColor(Color.LTGRAY)
    }

    private fun buildView() {
        bg.setColor(Color.BLACK)
        bg.cornerRadius = collapsedH / 2f

        // ---- compact layer (music playing, island collapsed)
        val artSize = minOf(dp(22), collapsedH - dp(6)).coerceAtLeast(dp(12))
        compactArt = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.DKGRAY)
            roundCorners(dp(6).toFloat())
        }
        eq = EqView(this)
        compactLayer = FrameLayout(this).apply {
            alpha = 0f
            visibility = View.GONE
            addView(
                compactArt,
                FrameLayout.LayoutParams(artSize, artSize, Gravity.START or Gravity.CENTER_VERTICAL)
                    .apply { marginStart = dp(11) }
            )
            addView(
                eq,
                FrameLayout.LayoutParams(
                    dp(20),
                    minOf(dp(14), collapsedH - dp(8)).coerceAtLeast(dp(8)),
                    Gravity.END or Gravity.CENTER_VERTICAL
                ).apply { marginEnd = dp(12) }
            )
        }

        // ---- media layer (full "now playing" card)
        mediaArt = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.DKGRAY)
            roundCorners(dp(12).toFloat())
        }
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
            addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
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
            addView(timeNow, LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(seek, LinearLayout.LayoutParams(0, dp(24), 1f))
            addView(timeTotal, LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.WRAP_CONTENT))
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
        mediaLayer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            alpha = 0f
            visibility = View.GONE
            addView(header)
            addView(
                seekRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            )
            addView(
                controls,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            )
        }

        // ---- notification layer
        notifIcon = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundCorners(dp(10).toFloat())
            visibility = View.GONE
        }
        notifTitle = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        notifText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.LTGRAY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val notifCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(notifTitle)
            addView(notifText)
        }
        notifLayer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            alpha = 0f
            visibility = View.GONE
            addView(notifIcon, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(14) })
            addView(notifCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        root = FrameLayout(this).apply {
            background = bg
            val full = ViewGroup.LayoutParams.MATCH_PARENT
            addView(compactLayer, FrameLayout.LayoutParams(full, full))
            addView(mediaLayer, FrameLayout.LayoutParams(full, full))
            addView(notifLayer, FrameLayout.LayoutParams(full, full))
            setOnClickListener {
                when (state) {
                    MEDIA, NOTIF -> setState(restState())
                    else -> if (hasMedia) setState(MEDIA)
                }
            }
        }
        applyPaddings()
    }

    // ---------------------------------------------------------------- state machine

    private fun isPlaying() = controller?.playbackState?.state == PlaybackState.STATE_PLAYING

    private fun restState() = if (hasMedia && isPlaying()) COMPACT else IDLE

    private fun scheduleCollapse() {
        handler.removeCallbacks(collapseRunnable)
        when (state) {
            MEDIA -> handler.postDelayed(collapseRunnable, MEDIA_HOLD_MS)
            NOTIF -> handler.postDelayed(collapseRunnable, NOTIF_HOLD_MS)
        }
    }

    private fun layerAlpha(layerIndex: Int, s: Int) = if (layerIndex == s - 1) 1f else 0f

    private fun fade(a0: Float, a1: Float, f: Float): Float {
        val k = if (a1 > a0) (f - 0.3f) / 0.7f else f / 0.35f
        return a0 + (a1 - a0) * k.coerceIn(0f, 1f)
    }

    private fun setState(new: Int) {
        if (new == state) {
            scheduleCollapse()
            return
        }
        state = new

        val w0 = lp.width
        val h0 = lp.height
        val x0 = lp.x
        val r0 = bg.cornerRadius
        val w1 = targetW(new)
        val h1 = targetH(new)
        val x1 = targetX(new)
        val r1 = targetR(new)
        val growing = (w1 + h1) > (w0 + h0)

        val layers = arrayOf<View>(compactLayer, mediaLayer, notifLayer)
        val a0 = FloatArray(3) { if (layers[it].visibility == View.VISIBLE) layers[it].alpha else 0f }
        val a1 = FloatArray(3) { layerAlpha(it, new) }

        animator?.cancel()
        for (i in 0..2) if (a1[i] > 0f) layers[i].visibility = View.VISIBLE
        updateEq()

        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (growing) 450L else 320L
            interpolator = if (growing) OvershootInterpolator(0.8f) else DecelerateInterpolator()
            addUpdateListener { a ->
                val p = a.animatedValue as Float
                val f = a.animatedFraction
                lp.width = (w0 + (w1 - w0) * p).toInt()
                lp.height = (h0 + (h1 - h0) * p).toInt()
                lp.x = (x0 + (x1 - x0) * p).toInt()
                bg.cornerRadius = (r0 + (r1 - r0) * p).coerceAtLeast(0f)
                for (i in 0..2) layers[i].alpha = fade(a0[i], a1[i], f)
                if (root.isAttachedToWindow) wm.updateViewLayout(root, lp)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    for (i in 0..2) {
                        if (layerAlpha(i, state) == 0f) {
                            layers[i].visibility = View.GONE
                        } else {
                            layers[i].alpha = 1f
                        }
                    }
                }
            })
            start()
        }

        scheduleCollapse()
        if (new == MEDIA) startTick()
    }

    private fun updateEq() {
        eq.running = state == COMPACT && isPlaying()
    }

    // ---------------------------------------------------------------- notifications

    fun showNotification(title: CharSequence?, text: CharSequence?, icon: Drawable? = null) {
        handler.post {
            notifTitle.text = title ?: ""
            notifText.text = text ?: ""
            notifText.visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
            notifIcon.setImageDrawable(icon)
            notifIcon.visibility = if (icon != null) View.VISIBLE else View.GONE
            setState(NOTIF)
        }
    }

    /** Lets you preview the music card from the settings screen without playing anything. */
    fun demoMedia() {
        handler.post {
            mediaTitle.text = "Your song title goes here"
            mediaArtist.text = "Artist name"
            timeNow.text = "1:24"
            timeTotal.text = "3:25"
            seek.progress = 0.41f
            seekRow.visibility = View.VISIBLE
            btnPlay.type = IconView.Type.PAUSE
            setState(MEDIA)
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

    private fun refreshMedia(announce: Boolean) {
        val c = controller
        val meta = c?.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
        if (c == null || meta == null || title.isNullOrBlank()) {
            hasMedia = false
            if (state == COMPACT || state == MEDIA) setState(IDLE)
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
            setState(MEDIA)
        } else if (state == IDLE && isPlaying()) {
            setState(COMPACT)
        }
    }

    private fun onPlayStateChanged() {
        refreshPlayUi()
        if (!hasMedia) return
        val playing = isPlaying()
        if (playing && state == IDLE) setState(COMPACT)
        if (!playing && state == COMPACT) setState(IDLE)
    }

    private fun refreshPlayUi() {
        btnPlay.type = if (isPlaying()) IconView.Type.PAUSE else IconView.Type.PLAY
        updateEq()
        startTick()
    }

    private fun togglePlay() {
        controller?.let { c ->
            if (isPlaying()) c.transportControls.pause() else c.transportControls.play()
        }
        scheduleCollapse()
    }

    private fun startTick() {
        handler.removeCallbacks(tick)
        if (controller != null) handler.post(tick)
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
