package com.mido.phonebridge.core

/**
 * Whether a request for a NEW secret may go as far as a consent card — and what to refuse with when
 * it may not.
 *
 * **Why this is a pure object and not `if`s in the route.** Every branch here is a refusal a human
 * will otherwise never see explained: the route's whole job is to *not* do something, so a bug
 * makes it silently do nothing, which is indistinguishable from success with a slow phone. The
 * 0.58.8 vault defect was exactly that shape (a tap that produced nothing), and it cost three
 * releases to find because no test could see it. This one is a total function with a case each.
 *
 * The order of the checks is part of the design: **the most specific, most actionable refusal wins**,
 * so the message never says "vault locked" to a caller whose real mistake was a duplicate name.
 */
object SecretAdd {

    /** What the caller is told, and the status the route answers with. */
    sealed interface Outcome {
        val code: String
        val status: Int

        /**
         * Raise the card. The route writes nothing; the human's SAVE is the only write.
         *
         * `widens` is carried here rather than recomputed in the UI, so the warning on the card is
         * decided by a tested rule.
         */
        data class OpenForm(val widens: Boolean) : Outcome {
            override val code: String = "ok"
            override val status: Int = 200
        }

        /** Refuse without raising a card. Every instance names why and what to do. */
        data class Refuse(
            override val code: String,
            override val status: Int,
            val detail: String,
        ) : Outcome
    }

    /**
     * Decide.
     *
     * @param nameExists the name is already stored (wrapped key present under that name). A card
     *   that says "approve to add" would be a lie when there is nothing to add, so this path must
     *   not raise one.
     * @param vaultState the vault's own state — a form that cannot save must not be offered.
     * @param promptReachable `PromptSurface` said this phone can raise a card, checked BEFORE
     *   enqueueing so the caller gets a refusal instead of a timeout that reads as indifference.
     * @param widens the request's hosts include one the stored secret does not have. Only relevant
     *   when the secret exists, which the `nameExists` branch already refuses.
     */
    fun decide(
        request: SecretAddRequest,
        nameExists: Boolean,
        vaultState: VaultState.State,
        promptReachable: Boolean,
    ): Outcome {
        if (nameExists) {
            return Outcome.Refuse(
                "name_exists",
                409,
                "'${request.name}' is already stored. This route only adds; edit it on the " +
                    "phone's Secrets screen (or read it with GET /secrets/${request.name})."
            )
        }

        when (vaultState) {
            // No vault has ever been created. The form could still be filled in — but SAVE would
            // create a vault, and creating one is a deliberate, human-chosen act with its own
            // prompt. Offering the form here would hide that step inside a save button.
            VaultState.State.ABSENT, VaultState.State.UNLOCKABLE -> {
                // Both can be saved into: ABSENT because SAVE is allowed to create the vault, and
                // UNLOCKABLE because it can be unlocked. Neither is a refusal.
            }
            VaultState.State.UNRECOVERABLE, VaultState.State.ORPHANED,
            VaultState.State.INVALIDATED -> return Outcome.Refuse(
                "vault_dead",
                409,
                "The vault cannot be opened on this phone (${vaultState.name.lowercase()}), so " +
                    "nothing could be saved into it. Reset the vault from Home first — that " +
                    "clears the dead vault only; rules, audit log and account stay."
            )
        }

        if (!promptReachable) {
            return Outcome.Refuse(
                "prompt_unreachable",
                403,
                "This phone cannot show an approval card right now. " +
                    "Preferences → Lock-screen popup (allow full-screen notifications), or " +
                    "Preferences → Draw over apps."
            )
        }

        return Outcome.OpenForm(widens = widens(request.hosts, existing = emptyList()))
    }

    /**
     * Does this request widen where a credential may travel?
     *
     * **Pure, and separate, because the answer becomes a sentence on the card.** The hosts are the
     * security boundary: one that is not already permitted is a new destination for a stored key,
     * and the human has to be told that in words rather than infer it from a list.
     *
     * `existing` is empty for a brand-new secret, where *every* host is new and a warning would be
     * noise — a new secret has no boundary to widen. The comparison is case-insensitive because a
     * hostname is.
     */
    fun widens(requested: List<String>, existing: List<String>): Boolean {
        if (requested.isEmpty()) return false
        val have = existing.map { it.trim().lowercase() }.toSet()
        return requested.any { it.trim().lowercase() !in have }
    }

    /** The one sentence the card shows when [widens] is true. Kept here so copy and rule travel. */
    fun wideningSentence(name: String): String =
        "this widens where '$name' may send the credential"
}
