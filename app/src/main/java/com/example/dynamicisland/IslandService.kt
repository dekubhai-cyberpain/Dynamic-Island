package com.example.dynamicisland

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Notification
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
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

        // Shown on the app's status screen so hotspot & bluetooth detection can be diagnosed.
        @Volatile var hotspotStatus = "unknown"
        @Volatile var hotspotIfaces = ""
        @Volatile var softApInfo = "not tried"
        @Volatile var btStatus = "none"

        // Island modes
        private const val IDLE = 0      // plain pill hugging the camera
        private const val COMPACT = 1   // one activity shown as a small pill
        private const val EXPANDED = 2  // one activity shown as a full card
        private const val DOCK = 3      // quick-launch app dock (triggered by long-pressing IDLE pill)

        // Activities, in swipe order. The numbers are also used by the settings screen.
        private const val A_MUSIC = 0
        private const val A_NOTIF = 1
        private const val A_HOT = 2
        private const val A_TIMER = 3
        private const val A_CHARGE = 4
        private const val A_CALL = 5
        private const val A_BT = 6
        private const val N = 7
        private const val L = 15 // layers: N compact + N cards + 1 dock layer

        private const val DEMO_MUSIC = 1
        private const val DEMO_NOTIF = 2
        private const val DEMO_HOT = 4
        private const val DEMO_TIMER = 8
        private const val DEMO_CHARGE = 16
        private const val DEMO_CALL = 32
        private const val DEMO_BT = 64

        private const val MEDIA_HOLD_MS = 6000L
        private const val OTHER_HOLD_MS = 5000L
        private const val DOCK_HOLD_MS = 6000L
        private const val NOTIF_LIFETIME_MS = 40_000L
        private const val PAUSE_GRACE_MS = 60_000L
        private const val CHARGE_SHOW_MS = 45_000L
        private const val BT_SHOW_MS = 12_000L
        private const val WIFI_AP_STATE_ENABLED = 13
        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val ACTION_BT_BATTERY_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        private const val EXTRA_BT_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"

        private val HOT_COLOR = Color.rgb(90, 230, 150)
        private val TIMER_COLOR = Color.rgb(255, 170, 60)
        private val TIMER_DONE_COLOR = Color.rgb(235, 80, 80)
        private val CALL_GREEN = Color.rgb(46, 158, 91)
        private val CALL_RED = Color.rgb(214, 69, 69)
        private val CALL_GRAY = Color.rgb(58, 58, 58)
        private val BT_BLUE = Color.rgb(75, 165, 255)
        private val ACTION_PILL_BG = Color.rgb(42, 42, 52)
    }

    private class NotifEntry(
        val key: String,
        val title: CharSequence?,
        val text: CharSequence?,
        val icon: Drawable?,
        val intent: PendingIntent?,
        val actions: List<Notification.Action>,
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
    private lateinit var cBtIcon: BluetoothView
    private lateinit var cBtText: TextView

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
    private lateinit var nActionRow: LinearLayout
    private lateinit var nActionBtn: Array<TextView>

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

    // bluetooth card
    private lateinit var btLayer: LinearLayout
    private lateinit var btIcon: BluetoothView
    private lateinit var btName: TextView
    private lateinit var btSub: TextView
    private lateinit var btBatt: BatteryView

    // quick-launch dock card
    private lateinit var dockLayer: LinearLayout
    private lateinit var dockSlots: Array<LinearLayout>
    private lateinit var dockIcons: Array<ImageView>
    private lateinit var dockLabels: Array<TextView>
    private val dockPackages = Array<String?>(4) { null }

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

    // bluetooth
    private var btDeviceName: String? = null
    private var btDeviceAddr: String? = null
    private var btBatteryPct: Int = -1
    private var btUntil: Long = 0L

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
            if (presence(A_BT)) bindBluetooth()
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

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent != null) onBluetoothBroadcast(intent)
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
        bindDockApps()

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
        val apFilter = IntentFilter(ACTION_WIFI_AP_STATE_CHANGED)
        val btFilter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            addAction(ACTION_BT_BATTERY_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(apStateReceiver, apFilter, RECEIVER_EXPORTED)
            registerReceiver(bluetoothReceiver, btFilter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(apStateReceiver, apFilter)
            registerReceiver(bluetoothReceiver, btFilter)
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
        try {
            unregisterReceiver(bluetoothReceiver)
        } catch (_: Exception) {
        }
        unregisterSoftAp()
        if (::root.isInitialized && root.isAttachedToWindow) wm.removeView(root)
        return super.onUnbind(intent)
    }

    private fun loadSettings() {
        for (i in 0 until N) enabled[i] = prefs.getBoolean("show_$i", true)
    }

    /** Called by the settings screen when a "show this card" switch or dock slot changes. */
    fun reloadSettings() {
        handler.post {
            loadSettings()
            if (::root.isInitialized) bindDockApps()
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
        DOCK -> minOf(screenW - dp(32), dp(320))
        else -> expandedW
    }

    private fun targetH(m: Int, a: Int) = when (m) {
        IDLE, COMPACT -> collapsedH
        DOCK -> collapsedH + dp(94)
        else -> collapsedH + when (a) {
            A_MUSIC -> dp(184)
            A_NOTIF -> if (hasNotifActions()) dp(138) else dp(100)
            A_HOT -> dp(92)
            A_TIMER -> dp(100)
            A_CHARGE -> dp(96)
            A_BT -> dp(96)
            else -> dp(150)
        }
    }

    private fun targetX(m: Int) = if (m == EXPANDED || m == DOCK) 0 else cutoutX

    private fun targetR(m: Int, a: Int) = when {
        m == IDLE || m == COMPACT -> collapsedH / 2f
        m == DOCK -> dp(32).toFloat()
        a == A_MUSIC -> dp(36).toFloat()
        a == A_CALL -> dp(32).toFloat()
        else -> dp(30).toFloat()
    }

    private fun layerIndex(m: Int, a: Int) = when (m) {
        COMPACT -> a
        EXPANDED -> N + a
        DOCK -> 2 * N
        else -> -1
    }

    private fun applyPaddings() {
        val top = collapsedH + dp(4)
        for (i in 0 until N) allLayers[N + i].setPadding(dp(22), top, dp(22), dp(20))
        allLayers[2 * N].setPadding(dp(18), collapsedH + dp(2), dp(18), dp(14))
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

    private fun boldText(size: Float, color: Int = Color.WHITE) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        setTypeface(typeface, Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun grayText(size: Float, lines: Int = 1) = TextView(this).apply {
        textSize = size
        setTextColor(Color.LTGRAY)
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun roundedImage(radiusDp: Int) = ImageView(this).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        roundCorners(dp(radiusDp).toFloat())
    }

    private fun pill(label: String, color: Int) = TextView(this).apply {
        text = label
        textSize = 12.5f
        setTextColor(Color.WHITE)
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(20).toFloat()
        }
        isClickable = true
    }

    private fun setPillColor(v: TextView, color: Int) {
        (v.background as? GradientDrawable)?.setColor(color)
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

    private fun column(vararg v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        for (x in v) addView(x)
    }

    private fun buildView() {
        bg.setColor(Color.BLACK)
        bg.cornerRadius = collapsedH / 2f
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val artSize = minOf(dp(22), collapsedH - dp(6)).coerceAtLeast(dp(12))
        val eqH = minOf(dp(14), collapsedH - dp(8)).coerceAtLeast(dp(8))

        // ================= compact wings (left icon + right info)
        compactArt = roundedImage(6).apply { setBackgroundColor(Color.DKGRAY) }
        eq = EqView(this)
        val cMusic = wing(compactArt, artSize, artSize, eq, dp(20), eqH)

        cNotifIcon = roundedImage(6).apply { setBackgroundColor(Color.DKGRAY) }
        cNotifCount = boldText(12f)
        val cNotif = wing(cNotifIcon, artSize, artSize, cNotifCount, wrap, wrap)

        cHot = HotspotView(this).apply { color = HOT_COLOR }
        cHotText = boldText(11f, HOT_COLOR)
        val cHotLayer = wing(cHot, artSize, artSize, cHotText, wrap, wrap)

        cRing = RingView(this)
        cTimerText = boldText(11f, TIMER_COLOR)
        val cTimer = wing(cRing, artSize, artSize, cTimerText, wrap, wrap)

        cBatt = BatteryView(this)
        cBattText = boldText(11f, Color.rgb(90, 230, 120))
        val cCharge = wing(cBatt, artSize + dp(6), artSize, cBattText, wrap, wrap)

        cCallIcon = roundedImage(11).apply { setBackgroundColor(CALL_GREEN) }
        cCallText = boldText(11f, CALL_GREEN)
        val cCall = wing(cCallIcon, artSize, artSize, cCallText, wrap, wrap)

        cBtIcon = BluetoothView(this).apply { color = BT_BLUE }
        cBtText = boldText(11f, BT_BLUE)
        val cBt = wing(cBtIcon, artSize, artSize, cBtText, wrap, wrap)

        // ================= card: music
        mediaArt = roundedImage(12).apply { setBackgroundColor(Color.DKGRAY) }
        mediaTitle = marqueeText(16f, Color.WHITE, true)
        mediaArtist = marqueeText(13f, Color.LTGRAY, false)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(mediaArt, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(14) })
            addView(column(mediaTitle, mediaArtist), LinearLayout.LayoutParams(0, wrap, 1f))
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

        // ================= card: notifications (with quick action buttons)
        nIcon = roundedImage(10)
        nTitle = boldText(15f)
        nText = grayText(13f, 2)
        nMore = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.GRAY)
        }
        nActionBtn = arrayOf(pill("", ACTION_PILL_BG), pill("", ACTION_PILL_BG))
        for (i in 0..1) {
            nActionBtn[i].setOnClickListener {
                try {
                    notifs.firstOrNull()?.actions?.getOrNull(i)?.actionIntent?.send()
                } catch (_: Exception) {
                }
                popup = false
                go(restMode(), cur, 0)
            }
        }
        nActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            addView(nActionBtn[0], LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(8) })
            addView(nActionBtn[1], LinearLayout.LayoutParams(0, dp(34), 1f))
        }
        val notifTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(nIcon, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(14) })
            addView(column(nTitle, nText, nMore), LinearLayout.LayoutParams(0, wrap, 1f))
            setOnClickListener { openNotification() }
        }
        notifLayer = card(false).apply {
            addView(notifTopRow)
            addView(nActionRow, LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(10) })
            setOnClickListener { openNotification() }
        }

        // ================= card: hotspot
        val hIcon = HotspotView(this).apply { color = HOT_COLOR }
        hTitle = boldText(16f).apply { text = "Hotspot on" }
        hSub = grayText(13f)
        hotLayer = card(true).apply {
            addView(hIcon, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(14) })
            addView(column(hTitle, hSub), LinearLayout.LayoutParams(0, wrap, 1f))
            setOnClickListener { openTethering() }
        }

        // ================= card: timer
        tRing = RingView(this)
        tLabel = grayText(13f)
        tTime = boldText(24f)
        val tStop = pill("Stop", CALL_GRAY).apply { setOnClickListener { stopTimer() } }
        val tAdd = pill("+1 min", CALL_GRAY).apply { setOnClickListener { addMinute() } }
        tButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(tStop)
            addView(tAdd, LinearLayout.LayoutParams(wrap, wrap).apply { marginStart = dp(8) })
        }
        timerLayer = card(true).apply {
            addView(tRing, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(14) })
            addView(column(tLabel, tTime), LinearLayout.LayoutParams(0, wrap, 1f))
            addView(tButtons)
            setOnClickListener { openTimerApp() }
        }

        // ================= card: charging
        chBatt = BatteryView(this)
        chTitle = boldText(22f)
        chSub = grayText(13f)
        chargeLayer = card(true).apply {
            addView(chBatt, LinearLayout.LayoutParams(dp(64), dp(44)).apply { marginEnd = dp(14) })
            addView(column(chTitle, chSub), LinearLayout.LayoutParams(0, wrap, 1f))
        }

        // ================= card: call
        callIcon = roundedImage(24).apply { setBackgroundColor(Color.DKGRAY) }
        callName = boldText(17f)
        callStatus = grayText(13f)
        callBtn = arrayOf(pill("", CALL_GRAY), pill("", CALL_GRAY))
        for (i in 0..1) {
            callBtn[i].setOnClickListener {
                try {
                    call?.actions?.getOrNull(i)?.actionIntent?.send()
                } catch (_: Exception) {
                }
                scheduleCollapse()
            }
        }
        val callHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(callIcon, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(14) })
            addView(column(callName, callStatus), LinearLayout.LayoutParams(0, wrap, 1f))
        }
        val callButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(callBtn[0], LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(10) })
            addView(callBtn[1], LinearLayout.LayoutParams(0, dp(44), 1f))
        }
        callLayer = card(false).apply {
            addView(callHeader)
            addView(callButtons, LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(14) })
            setOnClickListener { openCallApp() }
        }

        // ================= card: bluetooth device
        btIcon = BluetoothView(this).apply {
            color = BT_BLUE
            badge = true
        }
        btName = boldText(16f)
        btSub = grayText(13f)
        btBatt = BatteryView(this)
        btLayer = card(true).apply {
            addView(btIcon, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(14) })
            addView(column(btName, btSub), LinearLayout.LayoutParams(0, wrap, 1f))
            addView(btBatt, LinearLayout.LayoutParams(dp(44), dp(28)).apply { marginStart = dp(10) })
            setOnClickListener { openBluetoothSettings() }
        }

        // ================= quick-launch app dock (triggered on IDLE long-press)
        dockIcons = Array(4) {
            roundedImage(12).apply { setBackgroundColor(Color.rgb(34, 34, 44)) }
        }
        dockLabels = Array(4) {
            TextView(this).apply {
                textSize = 10.5f
                setTextColor(Color.LTGRAY)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        }
        dockSlots = Array(4) { idx ->
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                addView(dockIcons[idx], LinearLayout.LayoutParams(dp(42), dp(42)))
                addView(dockLabels[idx], LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(4) })
                setOnClickListener { launchDockApp(idx) }
            }
        }
        dockLayer = card(true).apply {
            gravity = Gravity.CENTER
            for (i in 0 until 4) {
                addView(dockSlots[i], LinearLayout.LayoutParams(0, wrap, 1f))
            }
        }

        // ================= page dots + root
        dots = DotsView(this).apply { alpha = 0f }

        allLayers = arrayOf(
            cMusic, cNotif, cHotLayer, cTimer, cCharge, cCall, cBt,
            mediaLayer, notifLayer, hotLayer, timerLayer, chargeLayer, callLayer, btLayer,
            dockLayer
        )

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
            onLongPress = { onIslandLongPress() }
        }
        applyPaddings()
    }

    // ---------------------------------------------------------------- gestures

    private fun pressFeedback(down: Boolean) {
        val s = if (down) 0.96f else 1f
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
            EXPANDED, DOCK -> go(restMode(), cur, 0)
        }
    }

    private fun onIslandLongPress() {
        if (mode != DOCK) {
            bindDockApps()
            popup = false
            go(DOCK, cur, 0)
        }
    }

    private fun onVertical(up: Boolean) {
        popup = false
        if (!up && mode == COMPACT) {
            go(EXPANDED, cur, 0)
        } else if (up && mode == EXPANDED && cur == A_NOTIF && (notifs.isNotEmpty() || (demo and DEMO_NOTIF) != 0)) {
            dismissCurrentNotification(0f)
        } else if (up && (mode == EXPANDED || mode == DOCK)) {
            go(restMode(), cur, 0)
        }
    }

    private fun dragBy(dx: Float) {
        if (mode == IDLE || mode == DOCK || animator?.isRunning == true) return
        val l = layerFor(mode, cur) ?: return
        handler.removeCallbacks(collapseRunnable)
        val canDismissNotif = active.size == 1 && cur == A_NOTIF && (notifs.isNotEmpty() || (demo and DEMO_NOTIF) != 0)
        if (active.size > 1 || canDismissNotif) {
            l.translationX = dx * 0.65f
            l.alpha = (1f - abs(dx) / dp(220)).coerceIn(0.25f, 1f)
        } else {
            l.translationX = dx * 0.2f
        }
    }

    private fun finishDrag(dx: Float, vx: Float) {
        val l = layerFor(mode, cur)
        val flick = abs(vx) > dp(450)
        val far = abs(dx) > dp(56)
        if (mode != IDLE && mode != DOCK && (far || (flick && abs(dx) > dp(12)))) {
            val d = if (flick) vx else dx
            if (active.size > 1) {
                val dir = if (d < 0) 1 else -1 // swipe left -> next card
                val next = active.indexOf(cur) + dir
                if (next in active.indices) {
                    popup = false
                    root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    go(mode, active[next], dir)
                    return
                }
            } else if (cur == A_NOTIF && (notifs.isNotEmpty() || (demo and DEMO_NOTIF) != 0)) {
                dismissCurrentNotification(if (d < 0) -1f else 1f)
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

    // ---------------------------------------------------------------- quick-launch dock

    private fun defaultDockApps(): List<String> {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(intent, 0)
            .map { it.activityInfo.packageName }
            .distinct()
            .filter { it != packageName }
        return resolved.take(4)
    }

    private fun bindDockApps() {
        if (!::root.isInitialized) return
        val defaults = defaultDockApps()
        val pm = packageManager
        for (i in 0 until 4) {
            val saved = prefs.getString("dock_$i", null)
            val pkg = if (!saved.isNullOrBlank()) saved else defaults.getOrNull(i)
            dockPackages[i] = pkg
            if (pkg != null) {
                try {
                    val info = pm.getApplicationInfo(pkg, 0)
                    dockIcons[i].setImageDrawable(pm.getApplicationIcon(info))
                    dockLabels[i].text = pm.getApplicationLabel(info)
                    dockSlots[i].visibility = View.VISIBLE
                } catch (_: Exception) {
                    dockIcons[i].setImageDrawable(null)
                    dockLabels[i].text = "App"
                    dockSlots[i].visibility = View.VISIBLE
                }
            } else {
                dockSlots[i].visibility = View.INVISIBLE
            }
        }
    }

    private fun launchDockApp(index: Int) {
        val pkg = dockPackages.getOrNull(index) ?: return
        root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        try {
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
            }
        } catch (_: Exception) {
        }
        popup = false
        go(restMode(), cur, 0)
    }

    // ---------------------------------------------------------------- state machine

    private fun builtinActive(now: Long) = bTimerEnd > 0 && (now < bTimerEnd || now < bTimerDoneUntil)

    private fun clockTimerActive(): Boolean {
        val t = clockTimer ?: return false
        return !t.countDown || t.whenMs > System.currentTimeMillis() - 2000L
    }

    private fun presence(a: Int): Boolean {
        if (!enabled[a]) return false
        val now = SystemClock.elapsedRealtime()
        return when (a) {
            A_MUSIC -> (demo and DEMO_MUSIC) != 0 ||
                (hasMedia && (isPlaying() || now - lastPlayingAt < PAUSE_GRACE_MS))
            A_NOTIF -> (demo and DEMO_NOTIF) != 0 || notifs.isNotEmpty()
            A_HOT -> (demo and DEMO_HOT) != 0 || hotspotOn
            A_TIMER -> (demo and DEMO_TIMER) != 0 || builtinActive(now) || clockTimerActive()
            A_CHARGE -> (demo and DEMO_CHARGE) != 0 || (pluggedIn && now < chargeUntil)
            A_CALL -> (demo and DEMO_CALL) != 0 || call != null
            else -> (demo and DEMO_BT) != 0 || (btDeviceName != null && now < btUntil)
        }
    }

    private fun computeActive() =
        listOf(A_MUSIC, A_NOTIF, A_HOT, A_TIMER, A_CHARGE, A_CALL, A_BT).filter { presence(it) }

    private fun best(): Int =
        intArrayOf(A_CALL, A_BT, A_TIMER, A_MUSIC, A_CHARGE, A_HOT, A_NOTIF)
            .firstOrNull { it in active } ?: active[0]

    private fun restMode() = if (active.isEmpty()) IDLE else COMPACT

    /** Re-evaluates which activities exist and moves the island if needed. */
    private fun sync(quiet: Boolean) {
        active = computeActive()
        if (!::root.isInitialized) return
        updateDots()
        if (quiet) return
        if (mode == DOCK) return
        if (active.isEmpty()) {
            if (mode != IDLE) go(IDLE, cur, 0)
            return
        }
        if (mode == IDLE) {
            go(COMPACT, best(), 0)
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
        if (!(mode == EXPANDED && popup)) returnAct = if (mode == IDLE || mode == DOCK) -1 else cur
        popup = true
        val dir = if (cur in active && active.indexOf(a) < active.indexOf(cur)) -1 else 1
        go(EXPANDED, a, dir)
    }

    private fun scheduleCollapse() {
        handler.removeCallbacks(collapseRunnable)
        if (mode != EXPANDED && mode != DOCK) return
        if (mode == DOCK) {
            handler.postDelayed(collapseRunnable, DOCK_HOLD_MS)
            return
        }
        // A ringing call stays open until you answer, decline or it stops.
        if (cur == A_CALL && call?.ringing == true && (demo and DEMO_CALL) == 0) return
        handler.postDelayed(collapseRunnable, if (cur == A_MUSIC) MEDIA_HOLD_MS else OTHER_HOLD_MS)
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
        for (i in 0 until L) {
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
        if (newMode == oldMode && (newMode == IDLE || newMode == DOCK || newAct == oldAct)) {
            scheduleCollapse()
            return
        }
        mode = newMode
        if (newMode == COMPACT || newMode == EXPANDED) cur = newAct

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

        val a0 = FloatArray(L)
        val a1 = FloatArray(L)
        val tx0 = FloatArray(L)
        val tx1 = FloatArray(L)
        val s0 = FloatArray(L)
        val s1 = FloatArray(L)
        val b0 = FloatArray(L)
        val b1 = FloatArray(L)
        for (i in 0 until L) {
            val l = allLayers[i]
            val visible = l.visibility == View.VISIBLE
            if (i == t) {
                a0[i] = if (visible) l.alpha else 0f
                tx0[i] = if (visible) l.translationX else dir * shift
                s0[i] = if (visible) l.scaleX else 0.88f
                b0[i] = if (visible) blurOf[i] else 18f
                a1[i] = 1f
                tx1[i] = 0f
                s1[i] = 1f
                b1[i] = 0f
            } else if (visible) {
                a0[i] = l.alpha
                tx0[i] = l.translationX
                s0[i] = l.scaleX
                b0[i] = blurOf[i]
                a1[i] = 0f
                tx1[i] = -dir * shift
                s1[i] = 0.94f
                b1[i] = 18f
            }
        }

        val wSpring = if (growing) Spring(0.62f, 14f) else Spring(0.85f, 14f)
        val hSpring = if (growing) Spring(0.55f, 11f) else Spring(0.85f, 12f)

        animator?.cancel()
        if (t >= 0) allLayers[t].visibility = View.VISIBLE
        updateEq()
        updateDots()
        if (mode != IDLE) startTick()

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
                for (i in 0 until L) {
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
                    if (mode == COMPACT && cur == A_NOTIF) wiggle(cNotifIcon)
                    if (mode == COMPACT && cur == A_CALL) wiggle(cCallIcon)
                    if (mode == COMPACT && cur == A_BT) pop(cBtIcon)
                }
            })
            start()
        }
        scheduleCollapse()
    }

    private fun updateEq() {
        val playing = isPlaying() || ((demo and DEMO_MUSIC) != 0 && !hasMedia)
        eq.running = playing
        if (::seek.isInitialized) seek.playing = playing
    }

    private fun wiggle(v: View) {
        ObjectAnimator.ofFloat(v, View.ROTATION, 0f, -20f, 16f, -10f, 6f, 0f).apply {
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

    private fun bindAll() {
        bindNotif()
        bindHotspot()
        bindTimer()
        bindCharge()
        bindCall()
        bindBluetooth()
    }

    private fun buzz() {
        try {
            getSystemService(Vibrator::class.java)
                ?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 150, 250, 150, 500), -1))
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- notifications

    private fun hasNotifActions(): Boolean {
        val e = notifs.firstOrNull() ?: return false
        return e.actions.isNotEmpty()
    }

    fun showNotification(title: CharSequence?, text: CharSequence?) =
        postNotification("test", title, text, null, null, emptyList())

    fun postNotification(
        key: String,
        title: CharSequence?,
        text: CharSequence?,
        icon: Drawable?,
        intent: PendingIntent?,
        actions: List<Notification.Action> = emptyList()
    ) {
        handler.post {
            notifs.removeAll { it.key == key }
            notifs.add(0, NotifEntry(key, title, text, icon, intent, actions, SystemClock.elapsedRealtime()))
            while (notifs.size > 5) notifs.removeAt(notifs.size - 1)
            bindNotif()
            handler.removeCallbacks(prune)
            handler.postDelayed(prune, 5000L)
            popUp(A_NOTIF)
        }
    }

    /** Called when any notification is removed: also clears timer and call entries. */
    fun removeNotification(key: String) {
        handler.post {
            var changed = false
            if (notifs.removeAll { it.key == key }) {
                bindNotif()
                changed = true
            }
            if (clockTimer?.key == key) {
                clockTimer = null
                changed = true
            }
            if (call?.key == key) {
                call = null
                changed = true
            }
            if (changed) sync(false)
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

            if (e.actions.isNotEmpty()) {
                nActionRow.visibility = View.VISIBLE
                for (i in 0..1) {
                    val act = e.actions.getOrNull(i)
                    if (act != null) {
                        nActionBtn[i].text = act.title
                        nActionBtn[i].visibility = View.VISIBLE
                    } else {
                        nActionBtn[i].visibility = View.GONE
                    }
                }
            } else {
                nActionRow.visibility = View.GONE
            }
        } else if ((demo and DEMO_NOTIF) != 0) {
            nTitle.text = "Messages"
            nText.text = "Hey! Are we still on for tonight?"
            nText.visibility = View.VISIBLE
            nMore.visibility = View.GONE
            nIcon.setImageDrawable(null)
            cNotifIcon.setImageDrawable(null)
            cNotifCount.text = "1"
            nActionRow.visibility = View.GONE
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

    private fun dismissCurrentNotification(slideDir: Float) {
        root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val l = layerFor(mode, A_NOTIF)
        val finishDismiss = {
            if (notifs.isNotEmpty()) {
                notifs.removeAt(0)
            } else if ((demo and DEMO_NOTIF) != 0) {
                demo = demo and DEMO_NOTIF.inv()
            }
            popup = false
            returnAct = -1
            if (l != null) {
                l.translationX = 0f
                l.alpha = 1f
            }
            if (notifs.isNotEmpty()) {
                bindNotif()
                if (l != null) {
                    l.alpha = 0f
                    l.translationX = dp(24).toFloat()
                    l.animate().alpha(1f).translationX(0f).setDuration(240L).start()
                }
                scheduleCollapse()
            } else {
                bindNotif()
                sync(false)
            }
        }
        if (l != null && slideDir != 0f) {
            l.animate()
                .translationX(slideDir * dp(180))
                .alpha(0f)
                .setDuration(190L)
                .withEndAction { finishDismiss() }
                .start()
        } else {
            finishDismiss()
        }
    }

    // ---------------------------------------------------------------- hotspot

    private fun registerSoftAp() {
        try {
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            val cbClass = Class.forName("android.net.wifi.WifiManager\$SoftApCallback")
            val proxy = Proxy.newProxyInstance(cbClass.classLoader, arrayOf(cbClass)) { _, method, args ->
                when (method.name) {
                    "onStateChanged" -> {
                        val state = args?.getOrNull(0) as? Int
                        if (state != null) {
                            softApState = state
                            evaluateHotspot()
                        }
                    }
                    "onConnectedClientsChanged" -> {
                        val list = args?.getOrNull(0) as? List<*>
                        if (list != null) {
                            softApClients = list.size
                            evaluateHotspot()
                        }
                    }
                }
                null
            }
            val regMethod = WifiManager::class.java.getMethod(
                "registerSoftApCallback",
                Executor::class.java,
                cbClass
            )
            regMethod.invoke(wifi, mainExecutor, proxy)
            softApProxy = proxy
            softApInfo = "registered"
        } catch (e: Throwable) {
            val cause = e.cause ?: e
            softApInfo = "unavailable (${cause.javaClass.simpleName})"
        }
    }

    private fun unregisterSoftAp() {
        val proxy = softApProxy ?: return
        try {
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            val cbClass = Class.forName("android.net.wifi.WifiManager\$SoftApCallback")
            val unregMethod = WifiManager::class.java.getMethod("unregisterSoftApCallback", cbClass)
            unregMethod.invoke(wifi, proxy)
        } catch (_: Throwable) {
        }
        softApProxy = null
    }

    /** Called after the user grants the location / nearby-devices permission. */
    fun reconnectHotspot() {
        handler.post {
            unregisterSoftAp()
            softApState = null
            registerSoftAp()
            evaluateHotspot()
        }
    }

    private fun reflectApEnabled(): Boolean? = try {
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        WifiManager::class.java.getMethod("isWifiApEnabled").invoke(wifi) as? Boolean
    } catch (_: Throwable) {
        null
    }

    private fun listInterfaces(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        try {
            val all = NetworkInterface.getNetworkInterfaces() ?: return out
            for (ni in all) {
                if (!ni.isUp || ni.isLoopback) continue
                val v4 = ni.interfaceAddresses.map { it.address }.filterIsInstance<Inet4Address>()
                if (v4.isEmpty()) continue
                out.add(ni.name to (v4[0].hostAddress ?: ""))
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun interfaceGuess(ifaces: List<Pair<String, String>>): String? {
        val re = Regex("^(ap|softap|swlan)\\d*$")
        return ifaces.firstOrNull { re.matches(it.first) }?.first
    }

    /** Best-effort count of connected devices when the system callback isn't available. */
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

    private fun evaluateHotspot() {
        handler.post {
            val ifaces = listInterfaces()
            hotspotIfaces = if (ifaces.isEmpty()) "none" else ifaces.joinToString { "${it.first} ${it.second}" }
            val soft = softApState
            val on: Boolean
            val method: String
            var iface: String? = null
            if (soft != null) {
                on = soft == WIFI_AP_STATE_ENABLED
                method = if (softApProxy != null) "system callback" else "ap broadcast"
            } else {
                val refl = reflectApEnabled()
                if (refl != null) {
                    on = refl
                    method = "wifi manager"
                } else {
                    iface = interfaceGuess(ifaces)
                    on = iface != null
                    method = "network interfaces"
                }
            }
            if (on && iface == null) iface = interfaceGuess(ifaces)
            hotspotClients = when {
                softApProxy != null -> softApClients
                on && iface != null -> countClients(iface)
                else -> 0
            }
            hotspotStatus = "${if (on) "ON" else "off"} (via $method)"
            if (on != hotspotOn) {
                hotspotOn = on
                if (on) hotspotSince = SystemClock.elapsedRealtime()
                bindHotspot()
                sync(false)
                if (on) popUp(A_HOT)
            } else {
                bindHotspot()
            }
        }
    }

    private fun bindHotspot() {
        if (!::root.isInitialized) return
        val elapsed = (SystemClock.elapsedRealtime() - hotspotSince).coerceAtLeast(0L)
        val time = fmtLong(elapsed)
        hSub.text = if (hotspotClients > 0) {
            "$hotspotClients device${if (hotspotClients > 1) "s" else ""} · $time"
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

    // ---------------------------------------------------------------- timers

    /** Starts the built-in timer (also used by the quick-start buttons in the app). */
    fun startTimer(seconds: Int) {
        handler.post {
            val now = SystemClock.elapsedRealtime()
            bTimerEnd = now + seconds * 1000L
            bTimerTotal = seconds * 1000L
            bTimerDoneUntil = 0L
            handler.removeCallbacks(timerFinish)
            handler.postDelayed(timerFinish, seconds * 1000L)
            bindTimer()
            popUp(A_TIMER)
        }
    }

    private fun stopTimer() {
        bTimerEnd = 0L
        bTimerDoneUntil = 0L
        handler.removeCallbacks(timerFinish)
        bindTimer()
        sync(false)
    }

    private fun addMinute() {
        val now = SystemClock.elapsedRealtime()
        if (bTimerEnd > now) {
            bTimerEnd += 60_000L
            bTimerTotal += 60_000L
        } else {
            bTimerEnd = now + 60_000L
            bTimerTotal = 60_000L
            bTimerDoneUntil = 0L
        }
        handler.removeCallbacks(timerFinish)
        handler.postDelayed(timerFinish, bTimerEnd - now)
        bindTimer()
        scheduleCollapse()
    }

    fun postClockTimer(
        key: String,
        label: CharSequence?,
        whenMs: Long,
        countDown: Boolean,
        intent: PendingIntent?
    ) {
        handler.post {
            val prev = clockTimer
            val remaining = if (countDown) (whenMs - System.currentTimeMillis()).coerceAtLeast(1000L) else 0L
            val isNew = prev == null || prev.key != key
            val total = if (isNew) remaining else maxOf(prev!!.total, remaining)
            val name = label?.toString()?.takeIf { it.isNotBlank() } ?: if (countDown) "Timer" else "Stopwatch"
            clockTimer = ClockTimer(key, name, whenMs, countDown, total, intent)
            bindTimer()
            if (isNew) popUp(A_TIMER) else sync(false)
        }
    }

    private fun openTimerApp() {
        try {
            clockTimer?.intent?.send()
        } catch (_: Exception) {
        }
        popup = false
        go(restMode(), cur, 0)
    }

    private fun bindTimer() {
        if (!::root.isInitialized) return
        val now = SystemClock.elapsedRealtime()
        val label: String
        val time: String
        val progress: Float
        var color = TIMER_COLOR
        var controls = false
        if (builtinActive(now)) {
            val rem = bTimerEnd - now
            controls = true
            if (rem > 0) {
                label = "Timer"
                time = fmtLong(rem + 999L)
                progress = if (bTimerTotal > 0) rem.toFloat() / bTimerTotal else 0f
            } else {
                label = "Time's up"
                time = "0:00"
                progress = 1f
                color = TIMER_DONE_COLOR
            }
        } else if (clockTimerActive()) {
            val t = clockTimer!!
            val wall = System.currentTimeMillis()
            if (t.countDown) {
                val rem = (t.whenMs - wall).coerceAtLeast(0L)
                label = t.label
                time = fmtLong(rem + 999L)
                progress = if (t.total > 0) rem.toFloat() / t.total else 0f
            } else {
                val el = (wall - t.whenMs).coerceAtLeast(0L)
                label = t.label
                time = fmtLong(el)
                progress = (el % 60_000L) / 60_000f
            }
        } else if ((demo and DEMO_TIMER) != 0) {
            label = "Timer"
            time = "3:42"
            progress = 0.6f
        } else {
            return
        }
        tLabel.text = label
        tTime.text = time
        cTimerText.text = time
        tRing.progress = progress
        cRing.progress = progress
        tRing.color = color
        cRing.color = color
        cTimerText.setTextColor(color)
        tButtons.visibility = if (controls) View.VISIBLE else View.GONE
    }

    // ---------------------------------------------------------------- charging

    private fun onBattery(i: Intent) {
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val full = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_FULL
        val wasPlugged = pluggedIn
        val wasFull = battFull
        battPct = pct
        pluggedIn = plugged
        battFull = full
        val first = !battInit
        battInit = true
        if (!::root.isInitialized) return
        bindCharge()
        val now = SystemClock.elapsedRealtime()
        if (first) return // already plugged in when the service started: don't announce
        if (plugged && !wasPlugged) {
            chargeUntil = now + CHARGE_SHOW_MS
            handler.postDelayed(recheck, CHARGE_SHOW_MS + 300L)
            popUp(A_CHARGE)
        } else if (!plugged && wasPlugged) {
            chargeUntil = 0L
            sync(false)
        } else if (plugged && full && !wasFull) {
            chargeUntil = now + CHARGE_SHOW_MS
            handler.postDelayed(recheck, CHARGE_SHOW_MS + 300L)
            popUp(A_CHARGE)
        }
    }

    private fun chargingWatts(): Float {
        return try {
            val bm = getSystemService(BatteryManager::class.java)
            val raw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            if (raw == Int.MIN_VALUE || raw == 0) return 0f
            val amps = if (abs(raw) < 20_000) abs(raw) / 1000f else abs(raw) / 1_000_000f
            val volts = (registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0) / 1000f
            amps * volts
        } catch (_: Exception) {
            0f
        }
    }

    private fun bindCharge() {
        if (!::root.isInitialized) return
        val demoOnly = (demo and DEMO_CHARGE) != 0 && !pluggedIn
        val pct = if (demoOnly) 78 else battPct.coerceAtLeast(0)
        val plugged = pluggedIn || demoOnly
        cBatt.level = pct
        chBatt.level = pct
        cBatt.charging = plugged
        chBatt.charging = plugged
        val pctText = "$pct%"
        cBattText.text = pctText
        chTitle.text = pctText

        val parts = ArrayList<String>()
        if (demoOnly) {
            parts.add("Fast charging")
            parts.add("24 min to full")
        } else {
            val watts = if (pluggedIn && !battFull) chargingWatts() else 0f
            parts.add(
                when {
                    battFull || pct >= 100 -> "Fully charged"
                    watts >= 15f -> "Fast charging"
                    pluggedIn -> "Charging"
                    else -> "On battery"
                }
            )
            if (watts in 1f..150f) parts.add("~${watts.toInt()} W")
            if (pluggedIn && !battFull) {
                val ms = try {
                    getSystemService(BatteryManager::class.java).computeChargeTimeRemaining()
                } catch (_: Exception) {
                    -1L
                }
                if (ms > 0) {
                    val min = (ms / 60_000L).toInt()
                    parts.add(if (min >= 60) "${min / 60} h ${min % 60} min to full" else "$min min to full")
                }
            }
        }
        chSub.text = parts.joinToString(" · ")
    }

    // ---------------------------------------------------------------- calls

    fun postCall(
        key: String,
        name: CharSequence?,
        icon: Drawable?,
        ringing: Boolean,
        whenMs: Long,
        actions: List<Notification.Action>,
        intent: PendingIntent?
    ) {
        handler.post {
            val prev = call
            call = CallEntry(key, name, icon, ringing, whenMs, actions, intent)
            bindCall()
            if (prev == null || prev.key != key || (ringing && !prev.ringing)) {
                popUp(A_CALL)
            } else {
                sync(false)
                scheduleCollapse() // e.g. ringing -> answered: let the card fold away
            }
        }
    }

    private fun actionColor(title: CharSequence?): Int {
        val t = title?.toString()?.lowercase() ?: ""
        return when {
            listOf("answer", "accept", "pick").any { t.contains(it) } -> CALL_GREEN
            listOf("decline", "reject", "hang", "end call", "dismiss", "ignore").any { t.contains(it) } -> CALL_RED
            else -> CALL_GRAY
        }
    }

    private fun bindCall() {
        if (!::root.isInitialized) return
        val c = call
        if (c != null) {
            callName.text = c.name ?: "Unknown caller"
            callIcon.setImageDrawable(c.icon)
            cCallIcon.setImageDrawable(c.icon?.constantState?.newDrawable(resources)?.mutate() ?: c.icon)
            for (i in 0..1) {
                val a = c.actions.getOrNull(i)
                if (a != null) {
                    callBtn[i].text = a.title
                    setPillColor(callBtn[i], actionColor(a.title))
                    callBtn[i].visibility = View.VISIBLE
                } else {
                    callBtn[i].visibility = View.GONE
                }
            }
        } else if ((demo and DEMO_CALL) != 0) {
            callName.text = "Alex Morgan"
            callIcon.setImageDrawable(null)
            cCallIcon.setImageDrawable(null)
            callBtn[0].text = "Decline"
            setPillColor(callBtn[0], CALL_RED)
            callBtn[1].text = "Answer"
            setPillColor(callBtn[1], CALL_GREEN)
            callBtn[0].visibility = View.VISIBLE
            callBtn[1].visibility = View.VISIBLE
        }
        bindCallTime()
    }

    private fun bindCallTime() {
        if (!::root.isInitialized) return
        val c = call
        if (c != null) {
            if (c.ringing) {
                callStatus.text = "Incoming call"
                cCallText.text = "Call"
            } else {
                val t = fmtLong((System.currentTimeMillis() - c.whenMs).coerceAtLeast(0L))
                callStatus.text = "Ongoing call · $t"
                cCallText.text = t
            }
        } else if ((demo and DEMO_CALL) != 0) {
            callStatus.text = "Incoming call"
            cCallText.text = "Call"
        }
    }

    private fun openCallApp() {
        try {
            call?.intent?.send()
        } catch (_: Exception) {
        }
        popup = false
        go(restMode(), cur, 0)
    }

    // ---------------------------------------------------------------- bluetooth

    private fun reflectBtBattery(device: BluetoothDevice): Int {
        return try {
            val m = BluetoothDevice::class.java.getMethod("getBatteryLevel")
            val lvl = m.invoke(device) as? Int ?: -1
            if (lvl in 0..100) lvl else -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun safeDeviceName(device: BluetoothDevice?): String? {
        if (device == null) return null
        return try {
            device.name?.takeIf { it.isNotBlank() } ?: device.address
        } catch (_: SecurityException) {
            "Bluetooth Device"
        }
    }

    private fun onBluetoothBroadcast(i: Intent) {
        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        when (i.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                val name = safeDeviceName(device) ?: "Bluetooth Audio"
                val addr = try { device?.address } catch (_: Exception) { null }
                val bat = if (device != null) reflectBtBattery(device) else -1
                btDeviceName = name
                btDeviceAddr = addr
                btBatteryPct = bat
                btUntil = SystemClock.elapsedRealtime() + BT_SHOW_MS
                btStatus = if (bat >= 0) "$name ($bat%)" else name
                if (::root.isInitialized) {
                    bindBluetooth()
                    handler.removeCallbacks(recheck)
                    handler.postDelayed(recheck, BT_SHOW_MS + 300L)
                    popUp(A_BT)
                }
            }
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                val addr = try { device?.address } catch (_: Exception) { null }
                if (addr == null || addr == btDeviceAddr) {
                    btDeviceName = null
                    btDeviceAddr = null
                    btBatteryPct = -1
                    btUntil = 0L
                    btStatus = "disconnected"
                    sync(false)
                }
            }
            ACTION_BT_BATTERY_CHANGED -> {
                val lvl = i.getIntExtra(EXTRA_BT_BATTERY_LEVEL, -1)
                val addr = try { device?.address } catch (_: Exception) { null }
                if (lvl in 0..100 && (addr == null || addr == btDeviceAddr || btDeviceName != null)) {
                    btBatteryPct = lvl
                    if (btDeviceName == null) btDeviceName = safeDeviceName(device) ?: "Bluetooth Device"
                    btStatus = "${btDeviceName ?: "Device"} ($lvl%)"
                    if (::root.isInitialized) bindBluetooth()
                }
            }
        }
    }

    private fun bindBluetooth() {
        if (!::root.isInitialized) return
        val demoOnly = (demo and DEMO_BT) != 0 && btDeviceName == null
        val name = if (demoOnly) "AirPods Pro" else (btDeviceName ?: return)
        val bat = if (demoOnly) 86 else btBatteryPct
        btName.text = name
        if (bat in 0..100) {
            btSub.text = "Connected · $bat% battery"
            cBtText.text = "$bat%"
            btBatt.level = bat
            btBatt.charging = false
            btBatt.visibility = View.VISIBLE
        } else {
            btSub.text = "Connected"
            cBtText.text = "BT"
            btBatt.visibility = View.GONE
        }
    }

    private fun openBluetoothSettings() {
        try {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
        popup = false
        go(restMode(), cur, 0)
    }

    // ---------------------------------------------------------------- demos

    fun demoMedia() = demoShow(DEMO_MUSIC, A_MUSIC)
    fun demoHotspot() = demoShow(DEMO_HOT, A_HOT)
    fun demoTimer() = demoShow(DEMO_TIMER, A_TIMER)
    fun demoCharge() = demoShow(DEMO_CHARGE, A_CHARGE)
    fun demoCall() = demoShow(DEMO_CALL, A_CALL)
    fun demoBluetooth() = demoShow(DEMO_BT, A_BT)
    fun demoDock() {
        handler.post {
            bindDockApps()
            popup = false
            go(DOCK, cur, 0)
        }
    }
    fun demoAll() = demoShow(
        DEMO_MUSIC or DEMO_NOTIF or DEMO_HOT or DEMO_TIMER or DEMO_CHARGE or DEMO_CALL or DEMO_BT, A_MUSIC
    )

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
            if ((bits and DEMO_HOT) != 0 && !hotspotOn) hotspotSince = SystemClock.elapsedRealtime() - 754_000L
            bindAll()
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
            mediaArt.animate().cancel()
            val targetArtScale = if (playing) 1f else 0.92f
            mediaArt.animate().scaleX(targetArtScale).scaleY(targetArtScale)
                .setDuration(280L)
                .setInterpolator(OvershootInterpolator(1.8f))
                .start()
        }
        updateEq()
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

    private fun fmtLong(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0L)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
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
