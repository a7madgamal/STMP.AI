package com.mido.phonebridge

import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import com.mido.phonebridge.core.SecretVault

/**
 * Unlocking the secret vault, in one place.
 *
 * **Why this is not a private method on a screen any more.** It was `MainActivity.lockOnLoad`,
 * which owned four things that only make sense together: the once-per-process prompt guard, the
 * two unrecoverable states, the reset dialog, and the unlock itself. The vault row moved to
 * Settings, so the logic had to either move with it or be duplicated — and a duplicated copy of a
 * biometric flow is the kind of thing that drifts silently, because the second copy is the one
 * nobody exercises.
 *
 * The states it distinguishes are not cosmetic:
 *
 *  - **Unrecoverable (0.14.x)** — the data key was wrapped without storing the IV, and AES-GCM
 *    cannot be unwrapped without it. The secrets are gone.
 *  - **Orphaned** — the prefs survived a reinstall but the Keystore key did not. Calling the
 *    normal unlock path here is a trap: `vaultKey()` mints a fresh key when the alias is missing,
 *    so the prompt appears, accepts a fingerprint, and then fails to unwrap every single time.
 *
 * Both dead ends get a reset offer rather than a cipher error on every attempt.
 *
 * **Why a tap on the row could do nothing at all (2026-12-09).** `BiometricPrompt` is created with
 * the Activity as its host and shows its dialog through the Activity's own fragment/threading
 * machinery. `MainActivity` already calls [ensureUnlocked] from `onCreate`, as soon as the app
 * opens — and that call sets the once-per-process guard. On a phone whose vault is dead (this one)
 * that early call puts up the reset dialog **before any fragment is attached**, the dialog is
 * dismissed, and from then on:
 *
 *  - the load-time call is skipped by the guard, and
 *  - the row's `force=true` call walks past the guard **but the dead-vault branch re-enters
 *    [offerReset], which has its own `ResetGuard`** — already set — and returns silently.
 *
 * So every tap after that produced literally nothing: no dialog, no prompt, no toast. A tap that
 * has no visible effect is worse than a declined prompt, because there is no evidence anything
 * happened. Mido, 2026-12-09: *"the secret vault card does nothing on click"*.
 *
 * The guards are right for the *automatic* prompt — they exist so a biometric prompt is not
 * re-raised on every screen switch — but they must never swallow an explicit tap. [ensureUnlocked]
 * therefore takes the guard state out of the automatic path and leaves it out when forced.
 */
object VaultUnlock {

    /**
     * Prompt to unlock (or create) the vault, once.
     *
     * @param force skip the once-per-process guard: the human tapped the row asking for it.
     * @param onChanged called after the state changed, so the caller can repaint.
     */
    fun ensureUnlocked(
        activity: FragmentActivity,
        force: Boolean = false,
        onChanged: () -> Unit,
    ) {
        if (SecretVault.isUnlocked()) return
        if (PromptGuard.attempted && !force) return
        PromptGuard.attempted = true

        if (SecretVault.isUnrecoverable(activity)) {
            offerReset(activity, Cause.MISSING_IV, onChanged, force)
            return
        }
        if (SecretVault.isOrphaned(activity)) {
            offerReset(activity, Cause.ORPHANED, onChanged, force)
            return
        }
        // **Present but unusable.** The Keystore keeps an invalidated key listed, so everything
        // above called this vault healthy and went to `VaultGate.unlock`, whose `prepareUnlockCipher`
        // threw `Key permanently invalidated` before a fingerprint was ever requested — the report
        // on 2026-12-09. It is a dead end like the other two and gets the same reset offer, with its
        // own honest copy.
        if (SecretVault.state(activity) == com.mido.phonebridge.core.VaultState.State.INVALIDATED) {
            offerReset(activity, Cause.INVALIDATED, onChanged, force)
            return
        }

        if (VaultGate.hasVault(activity)) {
            VaultGate.unlock(
                activity,
                onUnlocked = { Debug.log("vault unlocked (session open)"); onChanged() },
                onFailed = {
                    // Logged AND spoken to the human. A silent failure under a tapped row is the
                    // same dead tap in another form (2026-12-09).
                    Debug.log("vault unlock not completed: $it")
                    Toast.makeText(activity, it, Toast.LENGTH_LONG).show()
                    onChanged()
                },
            )
        } else {
            // First run: the same prompt authorises creating the vault.
            VaultGate.initialize(
                activity,
                onReady = { Debug.log("vault created (session open)"); onChanged() },
                onFailed = {
                    Debug.log("vault creation not completed: $it")
                    Toast.makeText(activity, it, Toast.LENGTH_LONG).show()
                    onChanged()
                },
            )
        }
    }

    /**
     * The once-per-process guard.
     *
     * Deliberately NOT per-activity: `onResume` runs on every screen switch, and a prompt that
     * reappears each time the human navigates is a prompt they learn to dismiss without reading —
     * which is exactly how a biometric gate stops being a gate.
     */
    private object PromptGuard {
        var attempted = false
    }

    /** Tests and a fresh process: forget that a prompt was attempted. */
    fun resetGuardForTest() {
        PromptGuard.attempted = false
    }

    /** Why the vault is dead. Each cause gets its own true sentence; none blame the human. */
    private enum class Cause { MISSING_IV, ORPHANED, INVALIDATED }

    private fun offerReset(
        activity: FragmentActivity,
        cause: Cause,
        onChanged: () -> Unit,
        force: Boolean,
    ) {
        // Automatic, once per process — a reset dialog re-raised on every screen switch is nagging.
        // An explicit tap reopens it: the human asked for this exact dialog, and the alternative is
        // the dead tap reported on 2026-12-09. `force` is not used to skip the REQUEST itself,
        // only to allow it a second time.
        if (ResetGuard.offered && !force) return
        ResetGuard.offered = true

        // A destroyed/leaving Activity cannot host that dialog, and `show()` on one throws
        // `BadTokenException` — which would look like the tap doing nothing, again. Say so instead.
        if (activity.isFinishing || activity.isDestroyed) {
            Debug.log("vault reset dialog skipped: activity is gone")
            return
        }

        // Two causes, one remedy, and the copy has to name the right one. Telling someone an old
        // build destroyed their vault when the truth is "you reinstalled and kept the config" is
        // a lie that makes them distrust the app instead of understanding it.
        val message = if (cause == Cause.INVALIDATED) {
            // The distinction matters: nothing was uninstalled and no old build wrote this. Android
            // deleted the key's authorisation — a lock-screen credential change, a restore, or an
            // OEM clean-up. Saying "unrecoverable" without saying why reads as corruption.
            "Android can no longer use the key that protects this vault — it was invalidated when " +
                "the phone's lock screen credential changed, or after a restore or system update.\n\n" +
                "No fingerprint can reopen it. Resetting clears the dead vault so you can create a " +
                "fresh one and re-add your secrets. Your gate rules, audit log and account are " +
                "untouched."
        } else if (cause == Cause.MISSING_IV) {
            "This vault was created by an earlier build that saved the key without the IV it " +
                "needs to be reopened. The secrets inside it cannot be recovered — this is a bug " +
                "in that build, not something you did.\n\n" +
                "Resetting clears the vault so you can create a fresh one and re-add your " +
                "secrets. Nothing else on the phone is affected."
        } else {
            "Your config was kept across the reinstall, but the vault's encryption key could not " +
                "come with it — Android deletes app keys on uninstall, always.\n\n" +
                "So the secrets themselves are gone. Your gate rules, audit log and account are " +
                "all intact. Resetting clears the dead vault so you can create a fresh one and " +
                "re-add your secrets; nothing else is touched."
        }

        android.app.AlertDialog.Builder(activity)
            .setTitle("Secret vault needs a reset")
            .setMessage(message)
            .setPositiveButton("reset vault") { _, _ ->
                SecretVault.destroy(activity)
                Debug.log("vault reset (${cause.name.lowercase()})")
                PromptGuard.attempted = false
                ResetGuard.offered = false
                ensureUnlocked(activity, force = true, onChanged = onChanged)
            }
            .setNegativeButton("not now", null)
            .show()
    }

    private object ResetGuard {
        var offered = false
    }
}
