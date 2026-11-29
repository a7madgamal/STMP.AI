package com.mido.phonebridge.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two facts behind "is anyone at the screen", and what a refusal says about them.
 *
 * **Why this is its own file.** `gate unavailable: screen off or device locked` was ONE sentence for
 * a policy refusal, a vault refusal, and a genuinely dark phone. On 2026-11-29 Mido had the vault
 * open and the gate on automatic, and the refusal was indistinguishable from "the mode is Paranoid"
 * — so a caller could do nothing with it. The refusal now names the door, and the log records both
 * facts for every gated request.
 *
 * The `why()` cases are pinned because the string ends up in a 403 body a human reads once.
 */
class AttendanceWhyTest {

    @Test
    fun `screen off and locked says both`() {
        assertEquals("screen off and device locked", Attendance(screenOn = false, deviceLocked = true).why())
    }

    @Test
    fun `screen off alone says only that`() {
        assertEquals("screen off", Attendance(screenOn = false, deviceLocked = false).why())
    }

    @Test
    fun `locked alone says only that`() {
        assertEquals("device locked", Attendance(screenOn = true, deviceLocked = true).why())
    }

    @Test
    fun `attended is screen on and not locked`() {
        assertTrue(Attendance(screenOn = true, deviceLocked = false).attended)
        assertFalse(Attendance(screenOn = false, deviceLocked = false).attended)
        assertFalse(Attendance(screenOn = true, deviceLocked = true).attended)
    }

    @Test
    fun `an attended phone is never described as locked`() {
        // The string is only meaningful when `attended` is false; this pins that the pair cannot
        // disagree — a bug here would print "device locked" for a phone in someone's hand.
        val a = Attendance(screenOn = true, deviceLocked = false)
        assertFalse(a.why().contains("locked"))
    }

    @Test
    fun `a phone with no lock screen reads as attended while in use`() {
        // The concrete Android reason `isDeviceLocked` is used instead of `isKeyguardLocked`:
        // `isKeyguardLocked` reports whether a keyguard EXISTS. With no lock screen configured it
        // can answer true on a phone the human is holding, which reads as "locked" forever.
        assertTrue(Attendance(screenOn = true, deviceLocked = false).attended)
    }
}
