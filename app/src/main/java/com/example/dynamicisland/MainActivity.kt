package com.example.dynamicisland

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
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var status: TextView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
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
        col.addView(button("Test island") {
            val s = IslandService.instance
            if (s == null) {
                Toast.makeText(this, "Accessibility service isn't running yet", Toast.LENGTH_SHORT).show()
            } else {
                s.showNotification("Hello!", "Your dynamic island works")
            }
        })
        col.addView(button("Test music card") {
            val s = IslandService.instance
            if (s == null) {
                Toast.makeText(this, "Accessibility service isn't running yet", Toast.LENGTH_SHORT).show()
            } else {
                s.demoMedia()
            }
        })
        col.addView(button("Test hotspot card") {
            val s = IslandService.instance
            if (s == null) {
                Toast.makeText(this, "Accessibility service isn't running yet", Toast.LENGTH_SHORT).show()
            } else {
                s.demoHotspot()
            }
        })
        col.addView(button("Demo: swipe through all cards") {
            val s = IslandService.instance
            if (s == null) {
                Toast.makeText(this, "Accessibility service isn't running yet", Toast.LENGTH_SHORT).show()
            } else {
                s.demoAll()
            }
        })
        col.addView(TextView(this).apply {
            text = "\nAlignment: the red pill should exactly cover your camera hole."
            textSize = 16f
        })
        slider("Width", "w", col)
        slider("Height", "h", col)
        slider("Horizontal position", "x", col)
        slider("Vertical position", "y", col)
        col.addView(button("Reset alignment") {
            getSharedPreferences("island", MODE_PRIVATE).edit().clear().apply()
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
            append("\nHotspot detection: ")
            append(IslandService.hotspotStatus)
            append("\nLast track seen: ")
            append(IslandNotificationListener.lastTitle ?: "none")
        }
    }
}
