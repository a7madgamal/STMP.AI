package com.mido.phonebridge.core

import org.json.JSONObject

/**
 * What a caller may say when it wants to OFFER an SSH connection to the phone.
 *
 * **No key field, and no pin field, and neither is an omission.** Mido, 2026-12-13: *"A, just make
 * sure it can never be automatically added and request my fingerprint regardless of gate settings"*.
 * The key is generated on the phone by `SshKeygen` when the human taps; the pin is established by
 * the first real connection, which is what makes trust-on-first-use mean anything. A type that
 * cannot carry either cannot be argued into carrying one later without deleting a test.
 *
 * **The refused fields are refusals by NAME, not unknown fields.** A caller that sends a private
 * key is trying to install its own credential on the phone — the inverse of the design — and must be
 * told so, not silently ignored. Same for a fingerprint: a caller that could propose the pin would
 * defeat the whole protection against a swapped server.
 *
 * Pure and Android-free so every refusal is a JVM test.
 */
data class SshAddRequest(
    val name: String,
    val host: String,
    val user: String,
    val port: Int,
    val description: String,
) {
    companion object {

        /** The five accepted keys, and nothing else. */
        val FIELDS: Set<String> = linkedSetOf("name", "host", "user", "port", "description")

        /**
         * Names that mean "here is the private key". Matched case-insensitively.
         *
         * Each has its own test case, because a rename (`identity` → `identity_file`) would
         * otherwise pass as an unknown field and be quietly dropped — which is precisely how a
         * credential reaches a place it should not.
         */
        val KEY_LIKE: Set<String> = linkedSetOf(
            "privatekey", "private_key", "private-key",
            "key", "pem", "identity", "identityfile", "identity_file", "identity-file",
            "passphrase", "password", "secret", "private",
        )

        /**
         * Names that mean "here is the pin". Refused separately from [KEY_LIKE] so the error says
         * the true thing: a proposed host key is a different attack from a proposed private key.
         */
        val PIN_LIKE: Set<String> = linkedSetOf(
            "hostkeyfingerprint", "host_key_fingerprint", "host-key-fingerprint",
            "fingerprint", "trusthostkey", "trust_host_key", "hostkey", "host_key",
        )

        // The dialog's own name rule, so a name accepted here is accepted there — one definition,
        // not two that drift.
        private val NAME = Regex("[a-z0-9][a-z0-9_-]{0,48}")

        /**
         * Parse and validate.
         *
         * @throws PluginError `key_not_accepted`, `host_key_not_accepted`, `unknown_field`, or
         *   `bad_request` naming the field and the rule.
         */
        fun parse(body: JSONObject): SshAddRequest {
            // 1. A private key, FIRST, so the refusal names the real problem instead of falling
            //    through to "unknown field" and reading as a typo.
            for (k in body.keys()) {
                if (k.lowercase() in KEY_LIKE) {
                    throw PluginError(
                        "key_not_accepted",
                        "'$k' is not accepted on this route: the key pair is generated ON the " +
                            "phone when you tap generate key, and no private key ever travels " +
                            "over the bridge. Send only ${FIELDS.joinToString(", ")}."
                    )
                }
            }

            // 2. A pin, for its own reason.
            for (k in body.keys()) {
                if (k.lowercase() in PIN_LIKE) {
                    throw PluginError(
                        "host_key_not_accepted",
                        "'$k' is not accepted: the host key is pinned by the phone on the first " +
                            "real connection. A caller that proposed the pin would remove the only " +
                            "protection against connecting to a substituted server."
                    )
                }
            }

            // 3. An allowlist, not a denylist.
            for (k in body.keys()) {
                if (k !in FIELDS) {
                    throw PluginError(
                        "unknown_field",
                        "'$k' is not a field of this route. Accepted: ${FIELDS.joinToString(", ")}."
                    )
                }
            }

            val name = body.optString("name", "").trim().lowercase()
            if (name.isEmpty()) throw PluginError("bad_request", "missing 'name'")
            if (!NAME.matches(name)) {
                throw PluginError(
                    "bad_request",
                    "'name' must be lowercase letters, digits, - or _ (1-49 chars). \"$name\" " +
                        "has something else."
                )
            }

            val host = body.optString("host", "").trim()
            if (host.isEmpty()) throw PluginError("bad_request", "missing 'host'")

            val user = body.optString("user", "").trim()
            if (user.isEmpty()) throw PluginError("bad_request", "missing 'user'")

            // Absent or null means the default; anything else must be a number in range. A string
            // "22" is accepted because every caller writes JSON by hand somewhere.
            val portRaw = if (body.has("port") && !body.isNull("port")) body.get("port") else 22
            val port = when (portRaw) {
                is Number -> portRaw.toInt()
                is String -> portRaw.trim().toIntOrNull()
                    ?: throw PluginError("bad_request", "'port' must be a number")
                else -> throw PluginError("bad_request", "'port' must be a number")
            }
            if (port !in 1..65535) {
                throw PluginError("bad_request", "'port' must be between 1 and 65535")
            }

            val description = body.optString("description", "").trim()
            if (description.length > MAX_DESCRIPTION) {
                throw PluginError(
                    "bad_request",
                    "'description' is ${description.length} characters; the limit is " +
                        "$MAX_DESCRIPTION."
                )
            }

            return SshAddRequest(name, host, user, port, description)
        }

        /** The same bound `SshConnection` enforces, imported rather than restated. */
        val MAX_DESCRIPTION: Int = com.mido.phonebridge.plugins.ssh.SshConnection.MAX_DESCRIPTION
    }
}
