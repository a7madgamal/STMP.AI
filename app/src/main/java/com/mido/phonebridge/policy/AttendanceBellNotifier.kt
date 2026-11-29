package com.mido.phonebridge.policy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.mido.phonebridge.Debug
import com.mido.phonebridge.R
import com.mido.phonebridge.VaultUnlockActivity
import java.util.concurrent.atomic.AtomicLong

/**
 * The doorbell: one notification when a request was refused because nobody was at the screen.
 *
 * **What it fixes.** `BridgeService` refuses an unattended request before anything is drawn, and the
 * vault prompt cannot rescue it — `VaultUnlockGate` runs above that check, and a `BiometricPrompt`
 * does not display over a locked keyguard. So the human saw nothing at all and the only trace was a
 * `403` in a response a scheduled caller collected and forgot. The phone now says it is waiting.
 *
 * **What it deliberately is not.** It approves nothing. There is no card, no action button and no
 * auto-approval: tapping it raises `VaultUnlockActivity`, and the request then walks its normal gate
 * where the human reads the real target. The bell opens a door; it never stands in for a person.
 *
 * **Deduplicated.** A polling caller must not fill the tray, so one notification is replaced rather
 * than added, keyed by a constant id — the same reasoning `FolderGrant.askOnce` uses.
 */
object AttendanceBellNotifier {

    private const val CHANNEL_ID = "stmp_waiting"
    private const val NOTIFICATION_ID = 0x53544D01 // "STM" + 1: stable, so re-posting replaces

    /** The last time a bell was posted, so a burst collapses to one. */
    private val lastPosted = AtomicLong(0L)
    private const val MIN_GAP_MS = 30_000L

    /**
     * Ring, unless one rang within [MIN_GAP_MS].
     *
     * @return true when a notification was posted.
     */
    fun ring(ctx: Context, endpoint: String, caller: String): Boolean {
        val now = System.currentTimeMillis()
        val previous = lastPosted.get()
        if (now - previous < MIN_GAP_MS) return false
        // CAS so two request threads cannot both pass the gap check and post twice.
        if (!lastPosted.compareAndSet(previous, now)) return false

        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Waiting requests", NotificationManager.IMPORTANCE_HIGH)
                    // The tray is readable on a locked screen; the text names an endpoint only.
                    .apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE }
            )
        }
        val intent = Intent(ctx, VaultUnlockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            // No EXTRA_ID: this is not an answer to a waiting caller, it is the human going to
            // unlock. The refused request is gone; a new attempt is what will proceed.
        }
        val pi = PendingIntent.getActivity(
            ctx, NOTIFICATION_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_stmp)
            .setContentTitle(AttendanceBell.TITLE)
            .setContentText(AttendanceBell.text(endpoint, caller))
            // A WAITING request, not a call: no full-screen intent, because it is the wrong tool
            // for "look at this later" and would fight the keyguard the notification exists to
            // survive.
            .setCategory(Notification.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        return try {
            nm.notify(NOTIFICATION_ID, n)
            Debug.log("bell: posted for $endpoint (attendance refused, vault shut)")
            true
        } catch (e: Exception) {
            Debug.log("bell: post failed (${e.javaClass.simpleName}): ${e.message}")
            false
        }
    }

    /** Testing seam: forget the gap so a test can ring twice. */
    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() = lastPosted.set(0L)
}
