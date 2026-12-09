package com.mido.phonebridge

import com.mido.phonebridge.ListenerAccess.Banner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The difference between "the permission is off" and "the binding dropped for a second".
 *
 * **Why this deserves a test file.** The home banner used `listenerRef != null` — a live object
 * reference — and presented a null as *"Notification access is off"*. On a Honor phone that banner
 * appeared repeatedly while Settings said Enabled, because Android rebinds the listener service
 * constantly and every `onListenerDisconnected` nulls the reference. The human was sent to a screen
 * that contradicted the app.
 *
 * The pairing is the whole point: permission-granted-but-unbound is NOT an error, and treating it as
 * one is the reported defect.
 */
class ListenerAccessTest {

    @Test
    fun `granted and bound has nothing to say`() {
        assertNull(ListenerAccess.banner(accessGranted = true, bound = true))
    }

    @Test
    fun `permission off is the only actionable case`() {
        assertEquals(Banner.PERMISSION_OFF, ListenerAccess.banner(accessGranted = false, bound = false))
        // Even if a stale service reference exists, a revoked permission outranks it.
        assertEquals(Banner.PERMISSION_OFF, ListenerAccess.banner(accessGranted = false, bound = true))
    }

    @Test
    fun `granted but unbound is CONNECTING, not access-off`() {
        // THE bug: this pair returned "access is off" and sent the human to Settings, which said
        // the opposite. It must read as a transient status.
        assertEquals(Banner.CONNECTING, ListenerAccess.banner(accessGranted = true, bound = false))
    }

    @Test
    fun `CONNECTING is not the same banner as PERMISSION_OFF`() {
        // Pinned as distinct because the fix is meaningless if a later edit collapses them back
        // into one "off" row.
        assertEquals(2, Banner.entries.size)
        assertEquals(
            false,
            Banner.CONNECTING == Banner.PERMISSION_OFF,
        )
    }
}
