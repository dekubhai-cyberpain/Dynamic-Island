package com.example.dynamicisland

import android.app.Notification
import android.content.ComponentName
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class IslandNotificationListener : NotificationListenerService() {

    companion object {
        // Also shown on the app's status screen to help debugging.
        @Volatile var connected = false
        @Volatile var sessionCount = 0
        @Volatile var lastTitle: String? = null

        /** The media session the island should follow. The island service picks this up when it starts. */
        @Volatile var controller: MediaController? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var msm: MediaSessionManager? = null

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { list -> update(list) }

    private fun update(list: List<MediaController>?) {
        sessionCount = list?.size ?: 0
        val pick = list?.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: list?.firstOrNull()
        controller = pick
        IslandService.instance?.attachController(pick)
    }

    override fun onListenerConnected() {
        connected = true
        try {
            val m = getSystemService(MediaSessionManager::class.java)
            val c = ComponentName(this, IslandNotificationListener::class.java)
            msm = m
            m.addOnActiveSessionsChangedListener(sessionsListener, c, handler)
            update(m.getActiveSessions(c))
        } catch (_: SecurityException) {
        }
    }

    override fun onListenerDisconnected() {
        connected = false
        msm?.removeOnActiveSessionsChangedListener(sessionsListener)
        controller = null
        IslandService.instance?.attachController(null)
    }

    private fun loadIcon(n: Notification): Drawable? = try {
        val large = n.getLargeIcon()
        if (large != null) {
            large.loadDrawable(this)
        } else {
            n.getSmallIcon()?.loadDrawable(this)?.mutate()?.also { it.setTint(Color.WHITE) }
        }
    } catch (_: Exception) {
        null
    }

    private fun isClockApp(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains("clock") || p.contains("alarm") || p.contains("timer") || p.contains("stopwatch")
    }

    private fun isAppAllowed(pkg: String): Boolean {
        val prefs = getSharedPreferences("island", MODE_PRIVATE)
        val filterMode = prefs.getString("notif_filter_mode", "all") ?: "all"
        if (filterMode != "selected") return true
        val allowed = prefs.getStringSet("allowed_apps", emptySet()) ?: emptySet()
        return pkg in allowed
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val n = sbn.notification
        if (sbn.packageName == packageName) return
        val extras = n.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)
        val showChrono = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER)

        // ---- phone calls (incoming and ongoing)
        if (n.category == Notification.CATEGORY_CALL) {
            val callType = extras.getInt("android.callType", 0) // 1 incoming, 2 ongoing, 3 screening
            val ringing = callType == 1 || (callType == 0 && !showChrono)
            val name = title?.takeIf { it.isNotBlank() } ?: text
            IslandService.instance?.postCall(
                sbn.key, name, loadIcon(n), ringing, n.`when`,
                n.actions?.toList() ?: emptyList(), n.contentIntent
            )
            return
        }

        // ---- timers / stopwatches from clock apps (they use a chronometer in an ongoing notification)
        if (showChrono && isClockApp(sbn.packageName)) {
            val countDown = extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
            IslandService.instance?.postClockTimer(sbn.key, title, n.`when`, countDown, n.contentIntent)
            return
        }

        // ---- everything else (filtered by per-app preference)
        if (sbn.isOngoing) return
        if (n.category == Notification.CATEGORY_TRANSPORT) return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (title.isNullOrBlank() && text.isNullOrBlank()) return
        if (!isAppAllowed(sbn.packageName)) return

        val actions = n.actions?.filter { it.actionIntent != null && !it.title.isNullOrBlank() } ?: emptyList()
        IslandService.instance?.postNotification(
            sbn.key, title, text, loadIcon(n), n.contentIntent, actions
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        IslandService.instance?.removeNotification(sbn.key)
    }
}
