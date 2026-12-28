package dev.cathode.bridge.media

import android.service.notification.NotificationListenerService

/**
 * Notification listener service registered solely so [MediaPlaybackController] can query
 * active media sessions via [android.media.session.MediaSessionManager.getActiveSessions].
 */
class CathodeMediaListenerService : NotificationListenerService()
