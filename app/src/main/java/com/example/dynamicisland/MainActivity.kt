package com.example.dynamicisland

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var statusGrid: LinearLayout
    private lateinit var diagText: TextView
    private lateinit var filterSummary: TextView
    private lateinit var dockSlotTitles: Array<TextView>
    private lateinit var dockSlotIcons: Array<ImageView>

    // Same order as the activity numbers inside IslandService.
    private val cardNames = arrayOf(
        "Music Player",
        "Notifications & Actions",
        "Personal Hotspot",
        "Timers & Stopwatch",
        "Battery & Charging",
        "Phone Calls",
        "Bluetooth Devices"
    )

    // Aesthetic OLED dark palette
    private val bgMain = Color.parseColor("#0A0A0F")
    private val bgCard = Color.parseColor("#14141E")
    private val bgTile = Color.parseColor("#1D1D2B")
    private val strokeCard = Color.parseColor("#252536")
    private val accentPrimary = Color.parseColor("#6366F1")
    private val accentCyan = Color.parseColor("#38BDF8")
    private val accentGreen = Color.parseColor("#34D399")
    private val accentRed = Color.parseColor("#F87171")
    private val textPrimary = Color.parseColor("#F8FAFC")
    private val textSecondary = Color.parseColor("#94A3B8")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(fill: Int, radiusDp: Int, strokeColor: Int = Color.TRANSPARENT) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(dp(1), strokeColor)
            }
        }

    private fun cardContainer(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg(bgCard, 20, strokeCard)
        setPadding(dp(18), dp(18), dp(18), dp(18))
    }

    private fun sectionTitle(title: String, subtitle: String? = null): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12))
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 17f
                setTextColor(textPrimary)
                setTypeface(typeface, Typeface.BOLD)
            })
            if (subtitle != null) {
                addView(TextView(this@MainActivity).apply {
                    text = subtitle
                    textSize = 12.5f
                    setTextColor(textSecondary)
                    setPadding(0, dp(2), 0, 0)
                })
            }
        }

    private fun pillButton(
        label: String,
        fillColor: Int = bgTile,
        txtColor: Int = textPrimary,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        textSize = 13.5f
        setTextColor(txtColor)
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = roundedBg(fillColor, 14, if (fillColor == bgTile) strokeCard else Color.TRANSPARENT)
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun withIsland(block: (IslandService) -> Unit) {
        val s = IslandService.instance
        if (s == null) {
            Toast.makeText(this, "Enable the Accessibility Service first", Toast.LENGTH_SHORT).show()
        } else {
            block(s)
        }
    }

    private fun slider(label: String, key: String, parent: LinearLayout) {
        val prefs = getSharedPreferences("island", MODE_PRIVATE)
        val value = prefs.getInt(key, 0)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(4))
        }
        val nameTv = TextView(this).apply {
            text = label
            textSize = 13.5f
            setTextColor(textPrimary)
        }
        val valTv = TextView(this).apply {
            text = "$value dp"
            textSize = 13f
            setTextColor(accentCyan)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.END
        }
        row.addView(nameTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(valTv)

        val sb = SeekBar(this).apply {
            max = 200
            progress = value + 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p - 100
                    valTv.text = "$v dp"
                    prefs.edit().putInt(key, v).apply()
                    IslandService.instance?.reloadCalibration()
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        parent.addView(row)
        parent.addView(sb)
    }

    private fun cardSwitch(index: Int, parent: LinearLayout) {
        val prefs = getSharedPreferences("island", MODE_PRIVATE)
        val sw = Switch(this).apply {
            text = cardNames[index]
            textSize = 14.5f
            setTextColor(textPrimary)
            isChecked = prefs.getBoolean("show_$index", true)
            setPadding(dp(4), dp(10), dp(4), dp(10))
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("show_$index", checked).apply()
                IslandService.instance?.reloadSettings()
            }
        }
        parent.addView(sw)
    }

    private data class AppEntry(
        val pkg: String,
        val label: String,
        val icon: Drawable
    )

    private fun loadInstalledApps(): List<AppEntry> {
        val pm = packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launchIntent, 0)
            .mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == packageName) return@mapNotNull null
                try {
                    val ai: ApplicationInfo = pm.getApplicationInfo(pkg, 0)
                    AppEntry(pkg, pm.getApplicationLabel(ai).toString(), pm.getApplicationIcon(ai))
                } catch (_: Exception) {
                    null
                }
            }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
        return apps
    }

    private fun openPerAppFilterDialog() {
        val prefs = getSharedPreferences("island", MODE_PRIVATE)
        val apps = loadInstalledApps()
        val selected = (prefs.getStringSet("allowed_apps", emptySet()) ?: emptySet()).toMutableSet()

        val listView = ListView(this).apply {
            dividerHeight = 0
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        listView.adapter = object : BaseAdapter() {
            override fun getCount() = apps.size
            override fun getItem(pos: Int) = apps[pos]
            override fun getItemId(pos: Int) = pos.toLong()
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup?): View {
                val item = apps[pos]
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                val icon = ImageView(this@MainActivity).apply {
                    setImageDrawable(item.icon)
                }
                val label = TextView(this@MainActivity).apply {
                    text = item.label
                    textSize = 14.5f
                    setTextColor(textPrimary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val cb = CheckBox(this@MainActivity).apply {
                    isChecked = item.pkg in selected
                    isClickable = false
                    isFocusable = false
                }
                row.addView(icon, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(12) })
                row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(cb)
                row.setOnClickListener {
                    if (item.pkg in selected) selected.remove(item.pkg) else selected.add(item.pkg)
                    cb.isChecked = item.pkg in selected
                }
                return row
            }
        }

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Select Notification Apps")
            .setView(listView)
            .setPositiveButton("Save (${selected.size})") { _, _ ->
                prefs.edit()
                    .putString("notif_filter_mode", "selected")
                    .putStringSet("allowed_apps", selected)
                    .apply()
                updateFilterAndDockUi()
            }
            .setNeutralButton("Allow All Apps") { _, _ ->
                prefs.edit().putString("notif_filter_mode", "all").apply()
                updateFilterAndDockUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openDockSlotPicker(slotIndex: Int) {
        val prefs = getSharedPreferences("island", MODE_PRIVATE)
        val apps = loadInstalledApps()
        val listView = ListView(this).apply {
            dividerHeight = 0
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        var dialog: AlertDialog? = null
        listView.adapter = object : BaseAdapter() {
            override fun getCount() = apps.size
            override fun getItem(pos: Int) = apps[pos]
            override fun getItemId(pos: Int) = pos.toLong()
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup?): View {
                val item = apps[pos]
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                val icon = ImageView(this@MainActivity).apply {
                    setImageDrawable(item.icon)
                }
                val label = TextView(this@MainActivity).apply {
                    text = item.label
                    textSize = 14.5f
                    setTextColor(textPrimary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                row.addView(icon, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(12) })
                row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.setOnClickListener {
                    prefs.edit().putString("dock_$slotIndex", item.pkg).apply()
                    IslandService.instance?.reloadSettings()
                    updateFilterAndDockUi()
                    dialog?.dismiss()
                }
                return row
            }
        }
        dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Choose App for Slot ${slotIndex + 1}")
            .setView(listView)
            .setNeutralButton("Reset Default") { _, _ ->
                prefs.edit().remove("dock_$slotIndex").apply()
                IslandService.instance?.reloadSettings()
                updateFilterAndDockUi()
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
    }

    private fun updateFilterAndDockUi() {
        val prefs = getSharedPreferences("island", MODE_PRIVATE)
        val mode = prefs.getString("notif_filter_mode", "all") ?: "all"
        val count = prefs.getStringSet("allowed_apps", emptySet())?.size ?: 0
        filterSummary.text = if (mode == "selected") {
            "Active filter: $count selected app${if (count == 1) "" else "s"}"
        } else {
            "Active filter: All installed apps"
        }

        val pm = packageManager
        val fallbackApps = loadInstalledApps()
        for (i in 0 until 4) {
            val saved = prefs.getString("dock_$i", null)
            val pkg = if (!saved.isNullOrBlank()) saved else fallbackApps.getOrNull(i)?.pkg
            if (pkg != null) {
                try {
                    val info = pm.getApplicationInfo(pkg, 0)
                    dockSlotIcons[i].setImageDrawable(pm.getApplicationIcon(info))
                    dockSlotTitles[i].text = pm.getApplicationLabel(info)
                } catch (_: Exception) {
                    dockSlotIcons[i].setImageDrawable(null)
                    dockSlotTitles[i].text = "Slot ${i + 1}"
                }
            } else {
                dockSlotIcons[i].setImageDrawable(null)
                dockSlotTitles[i].text = "Slot ${i + 1}"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bgMain
        window.navigationBarColor = bgMain

        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val gap = LinearLayout.LayoutParams(match, wrap).apply { bottomMargin = dp(16) }
        val btnGap = LinearLayout.LayoutParams(match, wrap).apply { bottomMargin = dp(10) }

        val rootCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgMain)
            setPadding(dp(18), dp(28), dp(18), dp(36))
        }

        // ---------------- Hero Header
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(18))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = "Dynamic Island"
                textSize = 26f
                setTextColor(textPrimary)
                setTypeface(typeface, Typeface.BOLD)
            })
            addView(TextView(this@MainActivity).apply {
                text = "Live Activities, Quick Dock & Smart Alerts"
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(2), 0, 0)
            })
        }
        val refreshPill = TextView(this).apply {
            text = "Refresh"
            textSize = 12.5f
            setTextColor(accentCyan)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBg(bgTile, 20, strokeCard)
            setOnClickListener { updateStatus() }
        }
        hero.addView(titleCol, LinearLayout.LayoutParams(0, wrap, 1f))
        hero.addView(refreshPill)
        rootCol.addView(hero)

        // ---------------- Status & Live Diagnostics Card
        val statusCard = cardContainer()
        statusCard.addView(sectionTitle("System Status", "Live service & sensor diagnostics"))
        statusGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        diagText = TextView(this).apply {
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBg(bgTile, 12)
        }
        statusCard.addView(statusGrid)
        statusCard.addView(diagText, LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(10) })
        rootCol.addView(statusCard, gap)

        // ---------------- Setup & Permissions Card
        val setupCard = cardContainer()
        setupCard.addView(sectionTitle("Permissions & Setup", "Required for overlay, media, hotspot & Bluetooth"))
        setupCard.addView(
            pillButton("1. Enable Accessibility Overlay", accentPrimary, Color.WHITE) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            btnGap
        )
        setupCard.addView(
            pillButton("2. Enable Notification & Media Access") {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            },
            btnGap
        )
        setupCard.addView(
            pillButton("3. Grant Hotspot & Bluetooth Permissions") {
                val perms = mutableListOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    "android.permission.NEARBY_WIFI_DEVICES"
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    perms.add(Manifest.permission.BLUETOOTH_CONNECT)
                }
                requestPermissions(perms.toTypedArray(), 1)
            },
            btnGap
        )
        setupCard.addView(
            pillButton("Restricted Settings? Open App Info", bgTile, textSecondary) {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            }
        )
        rootCol.addView(setupCard, gap)

        // ---------------- Per-App Notification Filter Card
        val filterCard = cardContainer()
        filterCard.addView(
            sectionTitle(
                "Per-App Notification Filter",
                "Choose which apps can pop up & show quick action buttons"
            )
        )
        filterSummary = TextView(this).apply {
            textSize = 13f
            setTextColor(accentCyan)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(12))
        }
        filterCard.addView(filterSummary)
        filterCard.addView(
            pillButton("Choose Allowed Apps", accentPrimary, Color.WHITE) {
                openPerAppFilterDialog()
            }
        )
        rootCol.addView(filterCard, gap)

        // ---------------- Quick-Launch Dock Card
        val dockCard = cardContainer()
        dockCard.addView(
            sectionTitle(
                "Quick-Launch App Dock",
                "Long-press the idle camera pill anywhere to launch these 4 apps"
            )
        )
        val dockRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(12))
        }
        dockSlotIcons = Array(4) { ImageView(this) }
        dockSlotTitles = Array(4) {
            TextView(this).apply {
                textSize = 11f
                setTextColor(textPrimary)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        }
        for (i in 0 until 4) {
            val slotBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = roundedBg(bgTile, 14, strokeCard)
                setPadding(dp(8), dp(12), dp(8), dp(12))
                isClickable = true
                addView(dockSlotIcons[i], LinearLayout.LayoutParams(dp(38), dp(38)))
                addView(dockSlotTitles[i], LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(6) })
                setOnClickListener { openDockSlotPicker(i) }
            }
            val lpSlot = LinearLayout.LayoutParams(0, wrap, 1f).apply {
                if (i < 3) marginEnd = dp(8)
            }
            dockRow.addView(slotBox, lpSlot)
        }
        dockCard.addView(dockRow)
        dockCard.addView(
            pillButton("Preview Quick-Launch Dock") {
                withIsland { it.demoDock() }
            }
        )
        rootCol.addView(dockCard, gap)

        // ---------------- Active Island Cards Toggles
        val cardsToggleCard = cardContainer()
        cardsToggleCard.addView(sectionTitle("Enabled Live Activities", "Toggle individual cards on or off"))
        for (i in cardNames.indices) cardSwitch(i, cardsToggleCard)
        rootCol.addView(cardsToggleCard, gap)

        // ---------------- Quick Timer & Card Demos Card
        val demoCard = cardContainer()
        demoCard.addView(sectionTitle("Quick Timer & Interactive Demos", "Preview cards directly on your island"))
        val timerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        val timers = listOf("1 min" to 60, "5 min" to 300, "10 min" to 600)
        for ((idx, pair) in timers.withIndex()) {
            val (label, seconds) = pair
            val lpTimer = LinearLayout.LayoutParams(0, wrap, 1f).apply {
                if (idx < timers.lastIndex) marginEnd = dp(8)
            }
            timerRow.addView(
                pillButton(label, bgTile, accentCyan) { withIsland { it.startTimer(seconds) } },
                lpTimer
            )
        }
        demoCard.addView(timerRow)

        val demos = listOf(
            "Music Card" to { s: IslandService -> s.demoMedia() },
            "Notification" to { s: IslandService -> s.showNotification("Messages", "Hey! Are we still on for tonight?") },
            "Bluetooth" to { s: IslandService -> s.demoBluetooth() },
            "Hotspot" to { s: IslandService -> s.demoHotspot() },
            "Timer" to { s: IslandService -> s.demoTimer() },
            "Charging" to { s: IslandService -> s.demoCharge() },
            "Incoming Call" to { s: IslandService -> s.demoCall() },
            "Quick Dock" to { s: IslandService -> s.demoDock() }
        )
        for (i in demos.indices step 2) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(8))
            }
            val (l1, fn1) = demos[i]
            row.addView(
                pillButton(l1) { withIsland(fn1) },
                LinearLayout.LayoutParams(0, wrap, 1f).apply { marginEnd = dp(8) }
            )
            if (i + 1 < demos.size) {
                val (l2, fn2) = demos[i + 1]
                row.addView(
                    pillButton(l2) { withIsland(fn2) },
                    LinearLayout.LayoutParams(0, wrap, 1f)
                )
            }
            demoCard.addView(row)
        }
        demoCard.addView(
            pillButton("Swipe Through All 7 Cards", accentPrimary, Color.WHITE) {
                withIsland { it.demoAll() }
            }
        )
        rootCol.addView(demoCard, gap)

        // ---------------- Camera Cutout Alignment Card
        val alignCard = cardContainer()
        alignCard.addView(
            sectionTitle(
                "Camera Cutout Alignment",
                "Line up the red preview pill so it hugs your camera hole"
            )
        )
        slider("Width", "w", alignCard)
        slider("Height", "h", alignCard)
        slider("Horizontal Position (X)", "x", alignCard)
        slider("Vertical Position (Y)", "y", alignCard)
        alignCard.addView(
            pillButton("Reset Alignment", bgTile, accentRed) {
                getSharedPreferences("island", MODE_PRIVATE).edit()
                    .remove("w").remove("h").remove("x").remove("y").apply()
                IslandService.instance?.reloadCalibration()
                recreate()
            },
            LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(12) }
        )
        rootCol.addView(alignCard, gap)

        updateFilterAndDockUi()
        setContentView(ScrollView(this).apply {
            setBackgroundColor(bgMain)
            addView(rootCol)
        })
    }

    override fun onResume() {
        super.onResume()
        IslandService.instance?.setPreview(true)
        try {
            NotificationListenerService.requestRebind(
                ComponentName(this, IslandNotificationListener::class.java)
            )
        } catch (_: Exception) {
        }
        updateStatus()
        updateFilterAndDockUi()
    }

    override fun onPause() {
        super.onPause()
        IslandService.instance?.setPreview(false)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        IslandService.instance?.reconnectHotspot()
        updateStatus()
    }

    private fun addStatusBadge(label: String, value: String, ok: Boolean) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val nameTv = TextView(this).apply {
            text = label
            textSize = 13.5f
            setTextColor(textPrimary)
        }
        val badgeTv = TextView(this).apply {
            text = value
            textSize = 12f
            setTextColor(if (ok) accentGreen else accentRed)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = roundedBg(
                if (ok) Color.parseColor("#132E24") else Color.parseColor("#32181C"),
                12
            )
        }
        row.addView(nameTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(badgeTv)
        statusGrid.addView(row)
    }

    private fun updateStatus() {
        val listenerEnabled = Settings.Secure
            .getString(contentResolver, "enabled_notification_listeners")
            ?.contains(packageName) == true
        val serviceRunning = IslandService.instance != null

        statusGrid.removeAllViews()
        addStatusBadge("Accessibility Overlay", if (serviceRunning) "ACTIVE" else "OFF", serviceRunning)
        addStatusBadge("Notification Access", if (listenerEnabled) "GRANTED" else "OFF", listenerEnabled)
        addStatusBadge(
            "Media & Notification Listener",
            if (IslandNotificationListener.connected) "CONNECTED" else "DISCONNECTED",
            IslandNotificationListener.connected
        )

        diagText.text = buildString {
            append("Media sessions: ${IslandNotificationListener.sessionCount}")
            append("  \u00B7  Last track: ${IslandNotificationListener.lastTitle ?: "none"}\n")
            append("Hotspot: ${IslandService.hotspotStatus} (${IslandService.softApInfo})\n")
            append("Bluetooth: ${IslandService.btStatus}")
        }
    }
}
