package com.mido.phonebridge.core

/**
 * Whether a request to OFFER a new SSH connection may reach a consent card — and what to refuse with
 * when it may not.
 *
 * **A total function, like its secrets sibling, for the same reason.** The route's whole job is to
 * not create anything, so a bug makes it silently do nothing — indistinguishable from success on a
 * slow phone. Mido, 2026-12-13 named the two requirements this encodes: *"make sure it can never be
 * automatically added and request my fingerprint regardless of gate settings"*.
 *
 * The biometric part is enforced by the GATE (`Route.requiresBiometric`, an absolute floor, and no
 * exception offer). This object only refuses the states in which no fingerprint could ever be
 * collected, which is the case that would otherwise decay into `approval_timeout` and read as a human
 * ignoring the caller.
 */
object SshAdd {

    sealed interface Outcome {
        val code: String
        val status: Int

        /** Raise the card. The route writes nothing; `generate key` in the dialog is the only write. */
        data object OpenForm : Outcome {
            override val code: String = "ok"
            override val status: Int = 200
        }

        data class Refuse(
            override val code: String,
            override val status: Int,
            val detail: String,
        ) : Outcome
    }

    /**
     * @param nameExists `ssh-<name>` is already stored. Checked FIRST: a card that says "approve to
     *   add" is a lie when there is nothing to add, and the human's finger would be spent on it.
     * @param vaultState a form that cannot save must not be opened.
     * @param promptReachable `PromptSurface` says a card can be raised at all.
     * @param biometricUsable a finger can actually be collected. **The new one.** False answers
     *   `biometric_required` rather than letting the modal block APPROVE forever.
     */
    fun decide(
        request: SshAddRequest,
        nameExists: Boolean,
        vaultState: VaultState.State,
        promptReachable: Boolean,
        biometricUsable: Boolean,
    ): Outcome {
        if (nameExists) {
            return Outcome.Refuse(
                "name_exists",
                409,
                "'${request.name}' is already a connection on this phone. This route only adds; " +
                    "open the SSH screen to change it, or read it in GET /help."
            )
        }

        when (vaultState) {
            VaultState.State.ABSENT, VaultState.State.UNLOCKABLE -> Unit
            VaultState.State.UNRECOVERABLE, VaultState.State.ORPHANED,
            VaultState.State.INVALIDATED -> return Outcome.Refuse(
                "vault_dead",
                409,
                "The vault cannot be opened on this phone (${vaultState.name.lowercase()}), so " +
                    "the connection could not be saved. Reset the vault from Home first."
            )
        }

        // Before the prompt check, because "no finger enrolled" is the more specific and more
        // actionable fact: this route can never be approved here, whatever the screen is doing.
        if (!biometricUsable) {
            return Outcome.Refuse(
                "biometric_required",
                403,
                "This route can only be approved with a fingerprint, and none is enrolled on this " +
                    "phone. Add one in Android settings, then retry. It is deliberately not " +
                    "approvable on a tap."
            )
        }

        if (!promptReachable) {
            return Outcome.Refuse(
                "prompt_unreachable",
                403,
                "This phone cannot show an approval card right now. Preferences → Lock-screen " +
                    "popup (allow full-screen notifications), or Preferences → Draw over apps."
            )
        }

        return Outcome.OpenForm
    }
}
