package com.example.dynamicisland

import android.app.Notification
import android.content.ComponentName
import android.graphics.Color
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

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val n = sbn.notification
        if (sbn.packageName == packageName || sbn.isOngoing) return
        if (n.category == Notification.CATEGORY_TRANSPORT) return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)
        val text = n.extras.getCharSequence(Notification.EXTRA_TEXT)
        if (title.isNullOrBlank() && text.isNullOrBlank()) return

        val icon = try {
            val large = n.getLargeIcon()
            if (large != null) {
                large.loadDrawable(this)
            } else {
                n.getSmallIcon()?.loadDrawable(this)?.mutate()?.also { it.setTint(Color.WHITE) }
            }
        } catch (_: Exception) {
            null
        }
        IslandService.instance?.postNotification(sbn.key, title, text, icon, n.contentIntent)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        IslandService.instance?.removeNotification(sbn.key)
    }
}
