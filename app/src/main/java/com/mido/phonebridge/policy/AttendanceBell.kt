package com.mido.phonebridge.policy

import com.mido.phonebridge.core.VaultState

/**
 * Should the phone ring a bell when a request was refused because nobody was there?
 *
 * **The missing doorbell.** With the vault shut and nobody at the screen, a request is refused at
 * the attendance check before anything is drawn. The human sees nothing — no card, no notification,
 * no sound — and the only trace is a `403` in a response a scheduled caller collects and forgets.
 * The vault prompt cannot help either: `VaultUnlockGate` runs above that check, and a
 * `BiometricPrompt` does not display over a locked keyguard.
 *
 * So the phone rings, once, deduplicated, saying which endpoint is waiting. Tapping it opens the
 * existing unlock screen. **It approves nothing** — the request still walks its normal gate
 * afterwards, where the human reads the real target.
 *
 * **Why the decision is a separate pure function.** A bell that rings when unlocking would not help
 * trains the human to ignore it, and its only value is that it always means something. That
 * asymmetry is worth a test, and a test is worth a function with no `Context` in it.
 */
object AttendanceBell {

    /**
     * Whether to ring.
     *
     * @param attended screen on and keyguard unlocked — the human could see a card right now.
     * @param needsVault the route signs or spends a stored credential.
     * @param vaultUnlocked the vault SESSION is open (`dataKey != null`), not a stored flag.
     * @param state whether a vault exists and can ever be opened.
     * @param mode the resolved gate mode for this request.
     */
    fun shouldRing(
        attended: Boolean,
        needsVault: Boolean,
        vaultUnlocked: Boolean,
        state: VaultState.State,
        mode: Mode,
    ): Boolean {
        // Somebody is looking: the normal card is the path, and a bell on top of a modal is noise.
        if (attended) return false
        // Nothing to unlock, so a bell would point at a prompt that changes nothing.
        if (!needsVault) return false
        // Already open: the obstacle is the MODE, and unlocking again fixes nothing. A bell for an
        // unfixable problem is worse than silence.
        if (vaultUnlocked) return false
        // A vault that can never be opened is a dead end, not a door: ABSENT needs creating,
        // ORPHANED/UNRECOVERABLE need a reset. Neither is something a tap on this bell does.
        if (state != VaultState.State.UNLOCKABLE) return false
        // Both modes refuse unattended work for the same reason — no vault session — so both get
        // the bell. Excluding DONT_DISTURB would silence exactly the overnight jobs most likely to
        // need it.
        return mode == Mode.PARANOID || mode == Mode.DONT_DISTURB
    }

    /**
     * The tray text: WHAT is waiting and WHO asked. Nothing else.
     *
     * Built from two values only, and pinned by a test, because the notification tray is readable
     * on a locked screen. A body, a header or a secret must never reach it.
     */
    fun text(endpoint: String, caller: String): String {
        val name = if (endpoint.length > 60) endpoint.take(57) + "…" else endpoint
        val who = if (caller.length > 40) caller.take(37) + "…" else caller
        return "$name — from $who. Unlock to review."
    }

    /** What the notification is titled. Short, and identical every time so the dedupe key is stable. */
    const val TITLE = "STMP has a request waiting"
}
