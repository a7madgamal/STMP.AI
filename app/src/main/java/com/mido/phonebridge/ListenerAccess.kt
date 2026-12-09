package com.mido.phonebridge

import android.content.Context
import androidx.core.app.NotificationManagerCompat

/**
 * Is STMP ALLOWED to read notifications — as opposed to *bound to the service right now*.
 *
 * **The bug this exists for.** The home banner read `BridgeService.listenerRef != null`, which is a
 * reference to a live `NotificationListenerService` instance. Android tears that binding down and
 * rebinds it constantly — on boot, after a process kill, and on an OEM's notification-listener
 * sweep — and each `onListenerDisconnected` nulls the reference. So with the permission fully
 * granted in Settings, the app kept saying *"Notification access is off"* and sending the human to a
 * screen that already read Enabled. Reported 2026-12-09 on a Honor phone: *"I keep losing the
 * fucking notification access. it reports it now although it's already enabled in the system"*.
 *
 * **The distinction, stated once:**
 *
 * - `accessGranted` — can STMP read notifications at all? A stored permission. This is what the
 *   banner is claiming, and this is what it must be computed from.
 * - `bound` — is the listener service connected this instant? Real, useful, and it changes by the
 *   second. It belongs on a diagnostics line, never as "access is off".
 *
 * Pure and separate so both can be unit-tested: the decision is a function of two facts, and the
 * wrong one being used as the other is exactly the defect.
 */
object ListenerAccess {

    /** The answer to "is notification access granted?", from the platform's own list. */
    fun accessGranted(ctx: Context): Boolean = try {
        NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
    } catch (e: Exception) {
        // An unreadable list is not "granted": claiming access we cannot prove is the same lie in
        // the other direction. Fail toward the check again, which is harmless.
        com.mido.phonebridge.Debug.log("listener access unreadable: ${e.message}")
        false
    }

    /**
     * What the home banner should say, given the permission and the live binding.
     *
     * @return null when there is nothing to warn about.
     */
    fun banner(accessGranted: Boolean, bound: Boolean): Banner? = when {
        // A real permission problem: only the human can fix it, and the row must say so.
        !accessGranted -> Banner.PERMISSION_OFF
        // Granted but not bound: the app repairs itself, so this is a status, not an alarm.
        !bound -> Banner.CONNECTING
        else -> null
    }

    enum class Banner {
        /** The permission is not granted. Actionable, and it deserves the warning colour. */
        PERMISSION_OFF,

        /**
         * Granted, binding missing right now. **Not an error** — a rebind is in flight or the
         * service is being restarted by the platform. Showing this as "access is off" is the bug.
         */
        CONNECTING,
    }
}
