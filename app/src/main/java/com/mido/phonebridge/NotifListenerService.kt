package com.mido.phonebridge

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

class NotifListenerService : NotificationListenerService() {
    private val tag = "NotifListener"

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(tag, "listener connected")
        NotifStore.seed(this)
        BridgeService.listenerRef = this
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.i(tag, "listener disconnected — requesting a rebind")
        BridgeService.listenerRef = null
        // **Repair the binding ourselves.** Android drops this connection on boot, after a process
        // kill, and on an OEM's listener sweep; without this the bridge silently stops seeing
        // notifications until something else happens to rebind it. The permission is untouched —
        // which is why the home banner must read the PERMISSION and not this reference
        // (2026-12-09: "I keep losing the access" while Settings said Enabled).
        //
        // Guarded because the platform throws here when the service is being torn down rather than
        // merely disconnected, and a crash in a listener callback is worse than a missed rebind.
        try {
            requestRebind(
                android.content.ComponentName(this, NotifListenerService::class.java)
            )
        } catch (e: Exception) {
            Log.w(tag, "requestRebind refused: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    override fun onDestroy() {
        BridgeService.listenerRef = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        // Ignore our own notifications (the approval prompt).
        if (sbn.packageName == packageName) return
        // Ignore ongoing/foreground-service noise? keep everything for now.
        if (sbn.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY != 0) {
            NotifStore.put(sbn)
            return
        }
        NotifStore.put(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        NotifStore.remove(sbn)
    }
}
