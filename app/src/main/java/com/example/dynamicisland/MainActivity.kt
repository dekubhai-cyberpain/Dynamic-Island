package com.example.dynamicisland

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var status: TextView

    // Same order as the activity numbers inside IslandService.
    private val cardNames = arrayOf("Music", "Notifications", "Hotspot", "Timers", "Charging", "Calls")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun heading(label: String) = TextView(this).apply {
        text = label
        textSize = 16f
        setPadding(0, dp(20), 0, dp(4))
    }

    /** Runs [block] on the island, or tells you to enable the accessibility service first. */
    private fun withIsland(block: (IslandService) -> Unit) {
        val s = IslandService.instance
        if (s == null) {
            Toast.makeText(this, "Accessibility service isn't running yet", Toast.LENGTH_SHORT).show()
        } else {
            block(s)
        }
    }

    private fun slider(label: String, key: String, parent: LinearLayout) {
        val prefs = getSharedPreferences("island", MODE_PRIVATE)
        val value = prefs.getInt(key, 0)
        val tv = TextView(this).apply {
            text = "$label: $value dp"
            setPadding(0, dp(10), 0, 0)
        }
        val sb = SeekBar(this).apply {
            max = 200
            progress = value + 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p - 100
                    tv.text = "$label: $v dp"
                    prefs.edit().putInt(key, v).apply()
                    IslandService.instance?.reloadCalibration()
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        parent.addView(tv)
        parent.addView(sb)
    }

    private fun cardSwitch(index: Int, parent: LinearLayout) {
        val prefs = getSharedPreferences("island", MODE_PRIVATE)
        parent.addView(Switch(this).apply {
            text = cardNames[index]
            isChecked = prefs.getBoolean("show_$index", true)
            setPadding(0, dp(6), 0, dp(6))
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("show_$index", checked).apply()
                IslandService.instance?.reloadSettings()
            }
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(20)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        col.addView(TextView(this).apply {
            text = "Dynamic Island"
            textSize = 22f
        })
        status = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(12), 0, dp(12))
        }
        col.addView(status)
        col.addView(button("Refresh status") { updateStatus() })

        // ---------------- setup
        col.addView(heading("Setup"))
        col.addView(button("1. Enable accessibility service") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        col.addView(button("2. Enable notification access") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        col.addView(button("Toggles greyed out? Open App info") {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        })
        col.addView(button("3. Allow hotspot detection (permission)") {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, "android.permission.NEARBY_WIFI_DEVICES"),
                1
            )
        })

        // ---------------- which cards
        col.addView(heading("Cards to show"))
        for (i in cardNames.indices) cardSwitch(i, col)

        // ---------------- timers
        col.addView(heading("Quick timer"))
        val timerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((label, seconds) in listOf("1 min" to 60, "5 min" to 300, "10 min" to 600)) {
            timerRow.addView(
                button(label) { withIsland { it.startTimer(seconds) } },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
        }
        col.addView(timerRow)

        // ---------------- tests
        col.addView(heading("Test the cards"))
        col.addView(button("Test notification") { withIsland { it.showNotification("Hello!", "Your dynamic island works") } })
        col.addView(button("Test music card") { withIsland { it.demoMedia() } })
        col.addView(button("Test hotspot card") { withIsland { it.demoHotspot() } })
        col.addView(button("Test timer card") { withIsland { it.demoTimer() } })
        col.addView(button("Test charging card") { withIsland { it.demoCharge() } })
        col.addView(button("Test call card") { withIsland { it.demoCall() } })
        col.addView(button("Demo: swipe through all cards") { withIsland { it.demoAll() } })

        // ---------------- alignment
        col.addView(heading("Alignment"))
        col.addView(TextView(this).apply {
            text = "The red pill should exactly cover your camera hole."
        })
        slider("Width", "w", col)
        slider("Height", "h", col)
        slider("Horizontal position", "x", col)
        slider("Vertical position", "y", col)
        col.addView(button("Reset alignment") {
            getSharedPreferences("island", MODE_PRIVATE).edit()
                .remove("w").remove("h").remove("x").remove("y").apply()
            IslandService.instance?.reloadCalibration()
            recreate()
        })
        setContentView(ScrollView(this).apply { addView(col) })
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

    private fun updateStatus() {
        val listenerEnabled = Settings.Secure
            .getString(contentResolver, "enabled_notification_listeners")
            ?.contains(packageName) == true
        status.text = buildString {
            append("Accessibility service: ")
            append(if (IslandService.instance != null) "running" else "NOT running")
            append("\nNotification access: ")
            append(if (listenerEnabled) "on" else "OFF")
            append("\nListener connected: ")
            append(if (IslandNotificationListener.connected) "yes" else "no")
            append("\nActive media sessions: ")
            append(IslandNotificationListener.sessionCount)
            append("\nLast track seen: ")
            append(IslandNotificationListener.lastTitle ?: "none")
            append("\n\nHotspot: ")
            append(IslandService.hotspotStatus)
            append("\nHotspot callback: ")
            append(IslandService.softApInfo)
            append("\nNetwork interfaces: ")
            append(IslandService.hotspotIfaces)
        }
    }
}
