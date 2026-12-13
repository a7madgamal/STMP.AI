package com.mido.phonebridge.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * What a caller may say when it wants to OFFER a new secret to the phone.
 *
 * **There is no value field, and that is the design, not an omission.** Mido, 2026-12-09:
 * *"opens a prefilled add dialogue, BUT NEVER THE SECRET FIELDS! CRITICAL"*. A type that cannot
 * hold a credential cannot leak one, cannot log one, cannot put one in an intent, and cannot be
 * repaired into doing so by a later "convenience". The only way to add a value stays a human typing
 * it into the form.
 *
 * **The keys are an ALLOWLIST, refused by name.** A body carrying `value`, `token`, `apiKey` or
 * anything else unknown is rejected `value_not_accepted` / `unknown_field` rather than ignored: a
 * caller that sent a credential must be told it was not stored, or it will believe it was.
 *
 * Pure and Android-free so every refusal is a JVM test — this is the object that decides whether a
 * card is ever raised, and getting that wrong is not something a device screenshot can catch.
 */
data class SecretAddRequest(
    val name: String,
    val docs: String,
    val key: String,
    val hosts: List<String>,
) {
    companion object {

        /** The four accepted keys, and nothing else. */
        val FIELDS: Set<String> = linkedSetOf("name", "docs", "key", "hosts")

        /**
         * Names that mean "here is the credential". Matched case-insensitively.
         *
         * Kept as a named set with its own test case each, because this list is the one place a
         * future rename could silently shrink the protection (`apiKey` → `api_key` would otherwise
         * pass as an unknown field and be ignored).
         */
        val VALUE_LIKE: Set<String> = linkedSetOf(
            "value", "secret", "token", "apikey", "api_key", "api-key",
            "password", "passwd", "clientsecret", "client_secret", "client-secret",
            "key_value", "keyvalue", "credential", "credentials", "bearer",
        )

        /**
         * Parse and validate, throwing a coded [PluginError] for anything that would make a card
         * misleading. Every message names the field and the rule, so the caller can repair it
         * without a second guess.
         *
         * @throws PluginError `value_not_accepted`, `unknown_field`, or `bad_request`.
         */
        fun parse(body: JSONObject): SecretAddRequest {
            // 1. NOTHING that smells of a credential, checked FIRST so the refusal names the
            //    real problem rather than falling through to "unknown field".
            for (k in body.keys()) {
                val lower = k.lowercase()
                if (lower in VALUE_LIKE) {
                    throw PluginError(
                        "value_not_accepted",
                        "'$k' is not accepted on this route: the value is typed by the human " +
                            "on the phone and never travels over the bridge. Send only " +
                            "${FIELDS.joinToString(", ")}."
                    )
                }
            }

            // 2. An allowlist, not a denylist: a field this type does not know must fail loudly,
            //    because the alternative is a caller believing it was used.
            for (k in body.keys()) {
                if (k !in FIELDS) {
                    throw PluginError(
                        "unknown_field",
                        "'$k' is not a field of this route. Accepted: " +
                            "${FIELDS.joinToString(", ")}."
                    )
                }
            }

            // 3. The vault's own authority for the name. Not restated here: a name is a policy
            //    unit and `SecretRules` is the single definition of what one may be.
            val name = body.optString("name", "").trim()
            if (name.isEmpty()) {
                throw PluginError("bad_request", "missing 'name'")
            }
            SecretRules.requireName(name)

            // 4. The two links are pointers, not credentials, so they are optional — but a
            //    non-https one is refused, because the card renders it as a link the human may tap.
            val docs = body.optString("docs", "").trim()
            val key = body.optString("key", "").trim()
            SecretRules.requireUrlOrEmpty("docs", docs)
            SecretRules.requireUrlOrEmpty("key", key)

            // 5. Every host through the allowlist validator, BEFORE a card exists. An invalid or
            //    widened rule must never reach a human as something they can approve.
            val hosts = hostsOf(body)
            for (h in hosts) com.mido.phonebridge.plugins.secrets.HostAllowlist.requireRule(h)

            return SecretAddRequest(name = name, docs = docs, key = key, hosts = hosts)
        }

        /**
         * `hosts` accepts an array of strings, or one comma/whitespace-separated string.
         *
         * Both, because the dialog's own field is a single text input and a caller reading this
         * plan will use the array. They must mean the same thing.
         */
        private fun hostsOf(body: JSONObject): List<String> {
            if (!body.has("hosts")) return emptyList()
            val raw = body.get("hosts")
            val parts: List<String> = when (raw) {
                is JSONArray -> (0 until raw.length()).map { raw.optString(it, "") }
                is String -> raw.split(',', ' ', '\n')
                JSONObject.NULL -> return emptyList()
                else -> throw PluginError(
                    "bad_request",
                    "'hosts' must be an array of strings or a comma-separated string"
                )
            }
            // Same rule as the dialog's `parseHosts`: empties are dropped so a trailing comma is
            // not an error, and duplicates collapse so the card cannot show the same host twice.
            // Distinct on the LOWERCASED value: `a.com` and `A.com` are the same hostname, and the
            // card that lists both would double a boundary that only exists once. The first spelling
            // wins, so the caller's own casing survives into the form.
            val seen = HashSet<String>()
            return parts.map { it.trim() }.filter { it.isNotEmpty() }
                .filter { seen.add(it.lowercase()) }
        }
    }
}
