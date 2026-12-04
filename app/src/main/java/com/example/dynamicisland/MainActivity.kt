package com.example.dynamicisland

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        layout.addView(TextView(this).apply {
            text = "Dynamic Island\n\nEnable both services below, then tap Test."
            textSize = 18f
            setPadding(0, 0, 0, pad)
        })
        layout.addView(Button(this).apply {
            text = "1. Enable accessibility service"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        layout.addView(Button(this).apply {
            text = "2. Enable notification access"
            setOnClickListener { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        })
        layout.addView(Button(this).apply {
            text = "Test island"
            setOnClickListener {
                val s = IslandService.instance
                if (s == null) {
                    Toast.makeText(this@MainActivity, "Accessibility service isn't running yet", Toast.LENGTH_SHORT).show()
                } else {
                    s.showNotification("Hello!", "Your dynamic island works")
                }
            }
        })
        setContentView(layout)
    }
}
