package com.antigravity.netflixadshield.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import android.service.notification.NotificationListenerService
import com.antigravity.netflixadshield.core.MediaSessionSnapshot
import com.antigravity.netflixadshield.core.WatchdogDecisionEngine

/**
 * Optional NotificationListenerService providing auxiliary MediaSession and media notification
 * metadata for Netflix playback & PiP ad detection. Never reads unrelated apps' notifications.
 */
class NetflixMediaSessionMonitor : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance = this
    }

    override fun onListenerDisconnected() {
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    companion object {
        private const val ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners"

        @Volatile
        var activeInstance: NetflixMediaSessionMonitor? = null
            private set

        fun isNotificationListenerEnabled(context: Context): Boolean {
            val appContext = context.applicationContext
            val expected = ComponentName(appContext, NetflixMediaSessionMonitor::class.java)
            val raw = Settings.Secure.getString(
                appContext.contentResolver,
                ENABLED_NOTIFICATION_LISTENERS
            ) ?: return false
            return raw.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .any {
                    it.equals(expected.flattenToString(), ignoreCase = true) ||
                        it.equals(expected.flattenToShortString(), ignoreCase = true)
                }
        }

        fun queryNetflixMediaSnapshot(context: Context): MediaSessionSnapshot? {
            if (!isNotificationListenerEnabled(context)) return null
            val appContext = context.applicationContext
            val component = ComponentName(appContext, NetflixMediaSessionMonitor::class.java)

            return try {
                val manager = appContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                val controller = manager
                    ?.getActiveSessions(component)
                    ?.firstOrNull { it.packageName == WatchdogDecisionEngine.DEFAULT_NETFLIX_PACKAGE }

                val playbackState = controller?.playbackState
                val isPlayingOrBuffering = playbackState?.state == PlaybackState.STATE_PLAYING ||
                    playbackState?.state == PlaybackState.STATE_BUFFERING
                val canSeek = playbackState != null &&
                    (playbackState.actions and PlaybackState.ACTION_SEEK_TO) != 0L

                val metadata = controller?.metadata
                val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                val subtitle = metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)

                val notificationText = readNetflixNotificationText()

                if (controller == null && notificationText == null) {
                    null
                } else {
                    MediaSessionSnapshot(
                        packageName = WatchdogDecisionEngine.DEFAULT_NETFLIX_PACKAGE,
                        isPlayingOrBuffering = isPlayingOrBuffering,
                        canSeek = canSeek,
                        durationMs = durationMs,
                        title = title,
                        subtitle = subtitle,
                        notificationText = notificationText
                    )
                }
            } catch (_: SecurityException) {
                null
            } catch (_: Throwable) {
                null
            }
        }

        private fun readNetflixNotificationText(): String? {
            val listener = activeInstance ?: return null
            val notifications = try {
                listener.activeNotifications
            } catch (_: Throwable) {
                return null
            } ?: return null

            val netflixNotif = notifications.firstOrNull {
                it.packageName == WatchdogDecisionEngine.DEFAULT_NETFLIX_PACKAGE
            } ?: return null

            val extras = netflixNotif.notification?.extras ?: return null
            val parts = listOfNotNull(
                extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim(),
                extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim(),
                extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim()
            ).filter { it.isNotEmpty() }

            return if (parts.isEmpty()) null else parts.joinToString(" · ")
        }
    }
}
