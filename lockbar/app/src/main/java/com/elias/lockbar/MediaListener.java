package com.elias.lockbar;

import android.service.notification.NotificationListenerService;

/**
 * Empty on purpose. Android only lets an app list and control other apps'
 * media sessions (MediaSessionManager.getActiveSessions) if the user has
 * granted it notification access, and that grant is tied to this component.
 */
public class MediaListener extends NotificationListenerService {
}
