package com.mido.phonebridge.core

/**
 * The HTTP verbs an upload route will send — the ONE place that decides it.
 *
 * **Why a verb parameter exists at all.** A store splits "create a record" from "attach a file to a
 * record that already exists" across two verbs on the same URL. AMO is the case that forced it:
 * `POST /api/v5/addons/upload/` creates the upload, `POST /addons/addon/<guid>/versions/` creates a
 * version, and attaching a source archive is `PATCH /addons/addon/<guid>/versions/<version>/`.
 * Hard-coding POST turned that third call into a guaranteed `405 Method POST not allowed` — and it
 * arrived only AFTER the whole archive had been streamed, which is the worst possible moment to
 * learn the verb was wrong. A `5 MB` body sent to a verb the endpoint does not accept is a transfer
 * that could never have succeeded.
 *
 * **Why a whitelist and not "anything the caller says".** `GET` and `HEAD` cannot carry a body, so
 * an "upload" with them is a contradiction. `DELETE` on an upload route is a request to destroy the
 * thing it was pointed at. All three are refused rather than sent, and refused PRE-GATE so the
 * refusal costs no approval tap (see the plugins' `validateUpload`).
 *
 * **Why this is shared rather than per-plugin.** It was copied into `OauthPlugin` and `JwtPlugin`,
 * which is fine for two and a trap for three: a store that needs `PUT`-only or a new verb would be
 * fixed in one copy and silently absent from the other. The rule is about HTTP, not about a
 * credential type, so it belongs next to the transport.
 */
object UploadMethod {

    /** The default when the caller names nothing. An upload's normal case is a create. */
    const val DEFAULT: String = "POST"

    /** Every verb an upload may be sent with. Order is the order the refusal lists them. */
    val ALLOWED: Set<String> = linkedSetOf("POST", "PATCH", "PUT")

    /**
     * The verb for a request, or a coded refusal.
     *
     * @param raw the caller's `method` query value, or null/blank when they named none.
     * @throws PluginError `bad_request` naming the accepted set, so the repair is visible without a
     *   second guess.
     */
    fun resolve(raw: String?): String {
        if (raw.isNullOrBlank()) return DEFAULT
        val method = raw.trim().uppercase()
        if (method !in ALLOWED) {
            throw PluginError(
                "bad_request",
                "'method' must be one of ${ALLOWED.joinToString(", ")} (got '$raw')"
            )
        }
        return method
    }

    /** A human sentence for the approval card: `POST` reads normally, the others are called out. */
    fun label(method: String): String =
        if (method == DEFAULT) DEFAULT else "$method (not a create)"
}
