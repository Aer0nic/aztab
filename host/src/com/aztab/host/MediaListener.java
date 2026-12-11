package com.aztab.host;

import android.service.notification.NotificationListenerService;

/** Exists only so the system grants us access to other apps' media sessions. */
public class MediaListener extends NotificationListenerService {
    @Override public void onListenerConnected() {
        HostService s = HostService.instance;
        if (s != null) s.onMediaAccessChanged();
    }
}
