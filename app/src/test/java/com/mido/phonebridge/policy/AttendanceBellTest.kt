package com.mido.phonebridge.policy

import com.mido.phonebridge.VaultNeed
import com.mido.phonebridge.core.VaultState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Should the phone ring a bell when a request is refused unattended?
 *
 * **The defect this exists for.** With the vault shut and nobody at the screen, every request is
 * refused at the attendance check before anything is drawn — no card, no notification, no sound —
 * and the vault prompt is unreachable twice over: `VaultUnlockGate` runs above that check, and
 * `BiometricPrompt` does not display over a locked keyguard. A scheduled caller gets a 403 and
 * forgets it; the human learns nothing. So there is a door with no bell on it.
 *
 * **The cases below are asymmetric on purpose.** A false POSITIVE (ringing when no unlock would
 * help) trains the human to ignore the bell — the expensive failure, because the bell's only value
 * is that it always means something. A false NEGATIVE just means a request waits to be noticed,
 * which is where it already was.
 *
 * These are written BEFORE the fix: cases 1 fails today because the decision does not exist.
 */
class AttendanceBellTest {

    private val absent = VaultState.State.ABSENT
    private val present = VaultState.State.UNLOCKABLE

    @Test
    fun `unattended, vault shut, route needs it - RING`() {
        // The whole reason for this file. Nothing else can tell the human there is work waiting.
        assertTrue(
            AttendanceBell.shouldRing(
                attended = false,
                needsVault = true,
                vaultUnlocked = false,
                state = present,
                mode = Mode.PARANOID,
            )
        )
    }

    @Test
    fun `unattended, vault shut, route does not need it - SILENT`() {
        // Nothing to unlock, so a bell would point at a prompt that changes nothing.
        assertFalse(
            AttendanceBell.shouldRing(
                attended = false,
                needsVault = false,
                vaultUnlocked = false,
                state = present,
                mode = Mode.PARANOID,
            )
        )
    }

    @Test
    fun `unattended, vault OPEN, paranoid - SILENT`() {
        // The mode is the obstacle, not the door. Unlocking again would do nothing, and a bell that
        // rings for an unfixable problem is worse than silence.
        assertFalse(
            AttendanceBell.shouldRing(
                attended = false,
                needsVault = true,
                vaultUnlocked = true,
                state = present,
                mode = Mode.PARANOID,
            )
        )
    }

    @Test
    fun `attended, vault shut - SILENT`() {
        // The normal card is the path; a bell on top of a modal is noise.
        assertFalse(
            AttendanceBell.shouldRing(
                attended = true,
                needsVault = true,
                vaultUnlocked = false,
                state = present,
                mode = Mode.PARANOID,
            )
        )
    }

    @Test
    fun `unattended, vault cannot ever open - SILENT`() {
        // ABSENT / ORPHANED / UNRECOVERABLE: there is no unlock to offer, so there is no door.
        for (state in listOf(absent, VaultState.State.ORPHANED, VaultState.State.UNRECOVERABLE)) {
            assertFalse(
                "state $state can never be opened, so it must not ring",
                AttendanceBell.shouldRing(
                    attended = false,
                    needsVault = true,
                    vaultUnlocked = false,
                    state = state,
                    mode = Mode.PARANOID,
                )
            )
        }
    }

    @Test
    fun `dont-disturb with a shut vault still rings`() {
        // DONT_DISTURB refuses unattended work for the SAME reason (no vault session), so the same
        // door applies. Excluding it would silence exactly the scheduled jobs most likely to run
        // at night.
        assertTrue(
            AttendanceBell.shouldRing(
                attended = false,
                needsVault = true,
                vaultUnlocked = false,
                state = present,
                mode = Mode.DONT_DISTURB,
            )
        )
    }

    // --- the text ---

    @Test
    fun `the bell names the endpoint and the caller, nothing else`() {
        val text = AttendanceBell.text("POST /secrets/todoist/call", "openclaw-virt")
        assertTrue(text, text.contains("POST /secrets/todoist/call"))
        assertTrue(text, text.contains("openclaw-virt"))
    }

    @Test
    fun `the bell never carries a body or a secret`() {
        // It is built from two values only, and this pins that nobody widens it later: the tray is
        // readable on a locked screen.
        val text = AttendanceBell.text("POST /gmail/messages/send", "phone")
        assertFalse(text, text.contains("body"))
        assertFalse(text, text.contains("token"))
        assertFalse(text, text.contains("***"))
    }

    @Test
    fun `a long endpoint is truncated, not scrolled off`() {
        val long = "POST /secrets/" + "x".repeat(300) + "/call"
        val text = AttendanceBell.text(long, "caller")
        assertTrue("the tray shows roughly 100 chars; this was ${text.length}", text.length < 200)
    }

    @Test
    fun `the decision agrees with VaultNeed about what a prompt could fix`() {
        // The bell exists only where `VaultNeed` would answer UNLOCK if a human were present. If the
        // two ever disagree, one of them is lying to either the caller or the human.
        val wouldUnlock = VaultNeed.decide(
            needsVault = true,
            unlocked = false,
            state = present,
            mode = Mode.PARANOID,
            canPresent = true,
        )
        assertEquals(VaultNeed.Action.UNLOCK, wouldUnlock)
        assertTrue(
            AttendanceBell.shouldRing(
                attended = false,
                needsVault = true,
                vaultUnlocked = false,
                state = present,
                mode = Mode.PARANOID,
            )
        )
    }
}
