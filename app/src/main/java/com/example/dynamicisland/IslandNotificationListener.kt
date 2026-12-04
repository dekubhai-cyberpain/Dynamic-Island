package com.example.dynamicisland

import android.app.Notification
import android.content.ComponentName
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class IslandNotificationListener : NotificationListenerService() {

    private val handler = Handler(Looper.getMainLooper())
    private var msm: MediaSessionManager? = null
    private var component: ComponentName? = null
    private var current: MediaController? = null
    private var lastKey: String? = null

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { list -> attach(list?.firstOrNull()) }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = announce()
    }

    override fun onListenerConnected() {
        try {
            val m = getSystemService(MediaSessionManager::class.java)
            val c = ComponentName(this, IslandNotificationListener::class.java)
            msm = m
            component = c
            m.addOnActiveSessionsChangedListener(sessionsListener, c, handler)
            attach(m.getActiveSessions(c).firstOrNull())
        } catch (_: SecurityException) {
        }
    }

    override fun onListenerDisconnected() {
        msm?.removeOnActiveSessionsChangedListener(sessionsListener)
        current?.unregisterCallback(callback)
        current = null
    }

    private fun attach(controller: MediaController?) {
        if (controller?.sessionToken == current?.sessionToken) return
        current?.unregisterCallback(callback)
        current = controller
        controller?.registerCallback(callback, handler)
        announce()
    }

    private fun announce() {
        val c = current ?: return
        val meta = c.metadata ?: return
        val title = meta.getString(MediaMetadata.METADATA_KEY_TITLE) ?: return
        val artist = meta.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        val key = "$title|$artist"
        if (key == lastKey) return
        lastKey = key
        IslandService.instance?.showMedia(c, title, artist)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val n = sbn.notification
        if (sbn.packageName == packageName || sbn.isOngoing) return
        if (n.category == Notification.CATEGORY_TRANSPORT) return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)
        val text = n.extras.getCharSequence(Notification.EXTRA_TEXT)
        if (title.isNullOrBlank() && text.isNullOrBlank()) return
        IslandService.instance?.showNotification(title, text)
    }
}
