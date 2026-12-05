package com.example.dynamicisland

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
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
import java.lang.reflect.Proxy
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executor
import kotlin.math.abs

class IslandService : AccessibilityService() {

    companion object {
        @Volatile var instance: IslandService? = null

        // Shown on the app's status screen so hotspot detection can be diagnosed.
        @Volatile var hotspotStatus = "unknown"
        @Volatile var hotspotIfaces = ""
        @Volatile var softApInfo = "not tried"

        // Island modes
        private const val IDLE = 0      // plain pill hugging the camera
        private const val COMPACT = 1   // one activity shown as a small pill
        private const val EXPANDED = 2  // one activity shown as a full card

        // Activities, in swipe order. The numbers are also used by the settings screen.
        private const val A_MUSIC = 0
        private const val A_NOTIF = 1
        private const val A_HOT = 2
        private const val A_TIMER = 3
        private const val A_CHARGE = 4
        private const val A_CALL = 5
        private const val N = 6
        private const val L = 12 // layers: N compact + N cards

        private const val DEMO_MUSIC = 1
        private const val DEMO_NOTIF = 2
        private const val DEMO_HOT = 4
        private const val DEMO_TIMER = 8
        private const val DEMO_CHARGE = 16
        private const val DEMO_CALL = 32

        private const val MEDIA_HOLD_MS = 6000L
        private const val OTHER_HOLD_MS = 5000L
        private const val NOTIF_LIFETIME_MS = 40_000L
        private const val PAUSE_GRACE_MS = 60_000L
        private const val CHARGE_SHOW_MS = 45_000L
        private const val WIFI_AP_STATE_ENABLED = 13
        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"

        private val HOT_COLOR = Color.rgb(90, 230, 150)
        private val TIMER_COLOR = Color.rgb(255, 170, 60)
        private val TIMER_DONE_COLOR = Color.rgb(235, 80, 80)
        private val CALL_GREEN = Color.rgb(46, 158, 91)
        private val CALL_RED = Color.rgb(214, 69, 69)
        private val CALL_GRAY = Color.rgb(58, 58, 58)
    }

    private class NotifEntry(
        val key: String,
        val title: CharSequence?,
        val text: CharSequence?,
        val icon: Drawable?,
        val intent: PendingIntent?,
        val time: Long
    )

    private class ClockTimer(
        val key: String,
        val label: String,
        val whenMs: Long,
        val countDown: Boolean,
        val total: Long,
        val intent: PendingIntent?
    )

    private class CallEntry(
        val key: String,
        val name: CharSequence?,
        val icon: Drawable?,
        val ringing: Boolean,
        val whenMs: Long,
        val actions: List<Notification.Action>,
        val intent: PendingIntent?
    )

    private lateinit var wm: WindowManager
    private lateinit var lp: WindowManager.LayoutParams
    private lateinit var root: SwipeFrame
    private lateinit var allLayers: Array<View>
    private lateinit var dots: DotsView

    // compact views
    private lateinit var compactArt: ImageView
    private lateinit var eq: EqView
    private lateinit var cNotifIcon: ImageView
    private lateinit var cNotifCount: TextView
    private lateinit var cHot: HotspotView
    private lateinit var cHotText: TextView
    private lateinit var cRing: RingView
    private lateinit var cTimerText: TextView
    private lateinit var cBatt: BatteryView
    private lateinit var cBattText: TextView
    private lateinit var cCallIcon: ImageView
    private lateinit var cCallText: TextView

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

    // timer card
    private lateinit var timerLayer: LinearLayout
    private lateinit var tRing: RingView
    private lateinit var tLabel: TextView
    private lateinit var tTime: TextView
    private lateinit var tButtons: LinearLayout

    // charging card
    private lateinit var chargeLayer: LinearLayout
    private lateinit var chBatt: BatteryView
    private lateinit var chTitle: TextView
    private lateinit var chSub: TextView

    // call card
    private lateinit var callLayer: LinearLayout
    private lateinit var callIcon: ImageView
    private lateinit var callName: TextView
    private lateinit var callStatus: TextView
    private lateinit var callBtn: Array<TextView>

    private val bg = GradientDrawable()
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("island", MODE_PRIVATE) }
    private val enabled = BooleanArray(N) { true }
    private var animator: ValueAnimator? = null
    private val blurOf = FloatArray(L)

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
    private var softApState: Int? = null
    private var softApClients = 0
    private var softApProxy: Any? = null

    // timers
    private var bTimerEnd = 0L      // built-in timer, elapsedRealtime; 0 = none
    private var bTimerTotal = 0L
    private var bTimerDoneUntil = 0L
    private var clockTimer: ClockTimer? = null

    // charging
    private var pluggedIn = false
    private var battFull = false
    private var battPct = -1
    private var chargeUntil = 0L
    private var battInit = false

    // calls
    private var call: CallEntry? = null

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
            if (mode == IDLE) return
            if (mode == EXPANDED && cur == A_MUSIC) updateProgress()
            if (presence(A_HOT)) bindHotspot()
            if (presence(A_TIMER)) bindTimer()
            if (presence(A_CALL)) bindCallTime()
            if (presence(A_CHARGE)) bindCharge()
            handler.postDelayed(this, if (mode == EXPANDED && cur == A_MUSIC) 300L else 500L)
        }
    }

    private val prune = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (notifs.removeAll { now - it.time > NOTIF_LIFETIME_MS }) {
                bindNotif()
                sync(false)
            }
            if (notifs.isNotEmpty()) handler.postDelayed(this, 5000L)
        }
    }

    private val recheck = Runnable { sync(false) }

    private val demoEnd = Runnable {
        demo = 0
        bindAll()
        sync(false)
    }

    private val hotspotPoll = object : Runnable {
        override fun run() {
            evaluateHotspot()
            handler.postDelayed(this, 3000L)
        }
    }

    private val timerFinish = Runnable {
        val now = SystemClock.elapsedRealtime()
        if (bTimerEnd > 0 && now + 150 >= bTimerEnd) {
            bTimerDoneUntil = now + 8000L
            bindTimer()
            buzz()
            popUp(A_TIMER)
            handler.postDelayed(recheck, 8300L)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent != null) onBattery(intent)
        }
    }

    private val apStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_WIFI_AP_STATE_CHANGED) {
                val state = intent.getIntExtra("wifi_state", -1)
                if (state != -1) {
                    softApState = state
                    evaluateHotspot()
                }
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        loadSettings()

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
        registerSoftAp()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(apStateReceiver, IntentFilter(ACTION_WIFI_AP_STATE_CHANGED), RECEIVER_EXPORTED)
        } else {
            registerReceiver(apStateReceiver, IntentFilter(ACTION_WIFI_AP_STATE_CHANGED))
        }
        handler.post(hotspotPoll)
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { onBattery(it) }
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
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {
        }
        try {
            unregisterReceiver(apStateReceiver)
        } catch (_: Exception) {
        }
        unregisterSoftAp()
        if (::root.isInitialized && root.isAttachedToWindow) wm.removeView(root)
        return super.onUnbind(intent)
    }

    private fun loadSettings() {
        for (i in 0 until N) enabled[i] = prefs.getBoolean("show_$i", true)
    }

    /** Called by the settings screen when a "show this card" switch changes. */
    fun reloadSettings() {
        handler.post {
            loadSettings()
            sync(false)
        }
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
        collapsedW = (baseW + dp(prefs.getInt("w", 0))).coerceAtLeast(dp(20))
        collapsedH = (baseH + dp(prefs.getInt("h", 0))).coerceAtLeast(dp(10))
        cutoutX = baseX + dp(prefs.getInt("x", 0))
        topY = (baseY + dp(prefs.getInt("y", 0))).coerceAtLeast(0)
    }

    private fun targetW(m: Int) = when (m) {
        IDLE -> collapsedW
        COMPACT -> collapsedW + dp(88)
        else -> expandedW
    }

    private fun targetH(m: Int, a: Int) = if (m != EXPANDED) collapsedH else collapsedH + when (a) {
        A_MUSIC -> dp(184)
        A_NOTIF -> dp(100)
        A_HOT -> dp(92)
        A_TIMER -> dp(100)
        A_CHARGE -> dp(96)
        else -> dp(150)
    }

    private fun targetX(m: Int) = if (m == EXPANDED) 0 else cutoutX

    private fun targetR(m: Int, a: Int) = when {
        m != EXPANDED -> collapsedH / 2f
        a == A_MUSIC -> dp(36).toFloat()
        a == A_CALL -> dp(32).toFloat()
        else -> dp(30).toFloat()
    }

    private fun layerIndex(m: Int, a: Int) = when (m) {
        COMPACT -> a
        EXPANDED -> N + a
        else -> -1
    }

    private fun applyPaddings() {
        val top = collapsedH + dp(4)
        for (i in 0 until N) allLayers[N + i].setPadding(dp(22), top, dp(22), dp(20))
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

    private
