package com.mido.phonebridge.plugins.jwt

import android.content.Context
import com.mido.phonebridge.Debug
import com.mido.phonebridge.core.ApprovalRow
import com.mido.phonebridge.core.OutboundVerb
import com.mido.phonebridge.core.Plugin
import com.mido.phonebridge.core.PluginError
import com.mido.phonebridge.core.ParamSpec
import com.mido.phonebridge.core.PluginStatus
import com.mido.phonebridge.core.Req
import com.mido.phonebridge.core.Resp
import com.mido.phonebridge.core.Route
import com.mido.phonebridge.core.SecretVault
import com.mido.phonebridge.core.Verb
import com.mido.phonebridge.plugins.files.FilesStore
import com.mido.phonebridge.plugins.oauth.MultipartNames
import com.mido.phonebridge.plugins.secrets.HostAllowlist
import com.mido.phonebridge.plugins.secrets.SecretBroker
import com.mido.phonebridge.policy.Mode
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Calls an API that authenticates with a signed JWT, without the secret or the token ever leaving
 * the phone.
 *
 * **The shape is the secret broker's, with one substitution.** The caller sends the same body
 * `POST /secrets/{name}/call` takes — `url`, `method`, `headers`, `query`, `body` — and writes
 * `***` where the token belongs. This plugin mints (or reuses) a token and hands the whole thing to
 * [SecretBroker], which is what makes the security properties identical: the per-credential host
 * allowlist, the refusal to follow redirects with a credential attached, the timeouts, and the
 * scrubbing of the credential out of the response are the same tested code rather than a second
 * implementation that could drift.
 *
 * **There is deliberately no route that returns a token.** A minted token is a live bearer
 * credential. Handing one back would mean a caller could use it outside the gate, which would make
 * the vault decorative — the point of this plugin is that the credential stays on the device and the
 * *call* is approved, not that the caller is issued with one.
 *
 * **Which credential is decided by the path, not the body.** `POST /jwt/{name}/call` carries the
 * name, so policy keys on `jwt:<name> × <verb>` and a per-credential rule is expressible — the same
 * reason `SecretPlugin` exists per secret.
 */
class JwtPlugin(
    private val ctx: Context,
    private val name: String,
) : Plugin {

    override val id: String = "jwt:$name"
    override val displayName: String = "JWT: $name"

    /**
     * This plugin's own SAF grant, over the folder uploads come from.
     *
     * **Not the OAuth plugin's grant.** Mido, 2026-11-19: *"each plugin should handle its own
     * secrets"* — and its own file grant, for the same reason: sharing `oauth_grant` would mean
     * turning the OAuth plugin off breaks a JWT upload. The folder NAME is shared.
     */
    private val store = FilesStore(ctx, grantPrefs = GRANT_PREFS)

    override fun routes(): List<Route> = listOf(
        Route(
            "POST",
            "/jwt/$name/call",
            "Call an API as the '$name' JWT credential",
            // FALLBACK verb, used only if `verbFor` returns null — i.e. a body too broken to name a
            // method. EXECUTE is the honest reading of "an outbound call of unknown effect", and a
            // route must be classifiable before its body parses.
            Verb.EXECUTE,
            // The real verb comes from the OUTBOUND method, exactly as the secret broker does it, so
            // "reads only" is expressible: a GET to a JWT API keys policy on READ and cannot be
            // silenced into also permitting a DELETE.
            verbFor = { req -> OutboundVerb.of(req.body.optString("method", "GET")) },
            // Pre-gate: input that can never succeed must not cost a human a tap. Only the SHAPE and
            // the host are checked here; the vault is not touched until after approval.
            validate = { req -> validate(req) },
            // The token is signed with a vault-held secret, and the card names the issuer from
            // plaintext config. Declaring it makes dispatch unlock BEFORE it builds rows, so a locked
            // vault becomes a fingerprint prompt rather than an instant `secret_locked` refusal after
            // the human already approved.
            needsVault = true,
        ) { req -> call(req) },

        Route(
            "POST",
            "/jwt/$name/upload",
            "Upload a file as the '$name' JWT credential",
            // Always a WRITE: an upload adds bytes to someone else's service, and the route decides
            // the method — there is no verb to derive from a caller.
            Verb.WRITE,
            params = listOf(
                ParamSpec(
                    "path",
                    "File name inside this plugin's granted folder. No separators.",
                    required = true,
                ),
                ParamSpec("url", "The https upload endpoint. Its host must be on the allowlist.", required = true),
                ParamSpec(
                    "field",
                    "Multipart part name for the file, restricted to [A-Za-z0-9_.-]. OMIT it to send " +
                        "the file as the whole body (Chrome Web Store); SET it for multipart (AMO).",
                ),
                ParamSpec(
                    "fields",
                    "Extra multipart text parts as a JSON object, e.g. {\"channel\":\"unlisted\"}. " +
                        "Only valid together with 'field'. Part names are restricted to " +
                        "[A-Za-z0-9_.-]; each one is listed on the approval card.",
                ),
                ParamSpec(
                    "method",
                    "POST (default), PATCH or PUT. A store that ATTACHES a file to an existing " +
                        "record needs PATCH, not POST — AMO's version source upload is PATCH.",
                ),
            ),
            // Two independent flags, two unrelated reasons, exactly as `files` has them:
            //   streamsRequest     -> MEMORY. Without it dispatch buffers the whole body into a
            //                         String, which a caller can make fatal before the gate.
            //   auditRequestBody   -> LEAKAGE. The audit stores bodies verbatim (32 KiB), so an
            //                         upload would write the first bytes of a real file into a log.
            streamsRequest = true,
            auditRequestBody = false,
            auditResponseBody = false,
            aiSummary = false,
            validate = { req -> validateUpload(req) },
            // The token is signed from a vault-held secret. Declaring this makes dispatch unlock
            // BEFORE it builds rows, so a locked vault is a fingerprint prompt rather than a
            // `secret_locked` refusal after the human already approved.
            needsVault = true,
        ) { req -> upload(req) }
    )

    /**
     * The card: which credential, what it will sign as, and exactly where the request goes.
     *
     * Implemented directly rather than through `rowsFor`, because this is a POST whose rows exist for
     * BOTH reads and writes — a GET through this route needs a target just as much as a POST does,
     * and the `rowsFor` default of "GET means no rows" would produce an approval the human cannot
     * judge.
     */
    private fun callRows(req: Req): List<ApprovalRow> {
        val url = req.body.optString("url", "(no url)")
        val method = req.body.optString("method", "GET").uppercase()
        val rows = mutableListOf<ApprovalRow>()

        // The friendly name leads: it is what the human recognises, and the URL is the detail.
        rows.add(ApprovalRow("CREDENTIAL", name, ApprovalRow.Style.NORMAL))

        // The issuer is the thing that decides WHOSE account this call is made against, so it is on
        // the card rather than left to be remembered.
        try {
            val entry = JwtStore.get(ctx, name)
            rows.add(ApprovalRow("ISSUER", entry.issuer, ApprovalRow.Style.MONO))
            rows.add(
                ApprovalRow(
                    "SIGNED",
                    "${entry.alg} · valid ${entry.ttlSeconds}s · sent as ${entry.scheme}",
                    ApprovalRow.Style.NORMAL,
                )
            )
        } catch (e: Exception) {
            // A missing config is not something to hide on the card: it means the call cannot work,
            // and the human should see that BEFORE approving.
            rows.add(ApprovalRow("CONFIG", "unreadable: ${e.message}", ApprovalRow.Style.WARN))
        }

        rows.add(ApprovalRow("TARGET", "$method $url", ApprovalRow.Style.MONO))
        req.body.optJSONObject("query")?.let { q ->
            val parts = buildList {
                for (k in q.keys()) {
                    val v = q.optString(k, "")
                    if (v.isNotBlank()) add("$k=$v")
                }
            }
            if (parts.isNotEmpty()) {
                rows.add(ApprovalRow("QUERY", parts.joinToString(", "), ApprovalRow.Style.MONO))
            }
        }

        val host = runCatching { java.net.URL(url).host }.getOrNull()
        if (host != null) rows.add(ApprovalRow("HOST", host, ApprovalRow.Style.WARN))

        // Where the token actually lands is a security fact, not a detail: the human is being asked
        // about a credential leaving the device, and "in a query string" is materially different from
        // "in a header" because query strings are written into upstream access logs.
        val placement = placementOf(req.body)
        rows.add(
            ApprovalRow(
                "TOKEN",
                when (placement) {
                    Placement.HEADER -> "inserted into the headers you supplied"
                    Placement.QUERY -> "inserted into the query string — this ends up in upstream logs"
                    Placement.BODY -> "inserted into the request body"
                    Placement.DEFAULT_HEADER -> "sent as the Authorization header"
                },
                if (placement == Placement.QUERY) ApprovalRow.Style.WARN else ApprovalRow.Style.NORMAL,
            )
        )

        val body = req.body.optString("body", "")
        if (body.isNotEmpty()) {
            com.mido.phonebridge.core.PayloadShape.of(body)?.let {
                rows.add(ApprovalRow("PAYLOAD", it, ApprovalRow.Style.NORMAL))
            }
            rows.add(ApprovalRow("BODY", body, ApprovalRow.Style.LONG))
        }
        return rows
    }

    // --- upload ---------------------------------------------------------------

    /**
     * The card for an UPLOAD, which is NOT the call card.
     *
     * The call card reads its target from the BODY; an upload's body is the file, so its target and
     * its part names are QUERY parameters. Sharing one builder is what produced `TARGET GET
     * (no url)` on the OAuth route (fixed there in `0407095`) — the same shape existed here, waiting
     * for the first upload route. So this branches on the route TEMPLATE, before any row is built.
     */
    override fun describeRows(req: Req): List<ApprovalRow> {
        if (req.path == "/jwt/{name}/upload") return uploadRows(req)
        return callRows(req)
    }

    private fun uploadRows(req: Req): List<ApprovalRow> {
        val rows = mutableListOf<ApprovalRow>()
        rows.add(ApprovalRow("CREDENTIAL", name, ApprovalRow.Style.NORMAL))

        // What the signature will look like to the far end. The issuer decides WHOSE application
        // this is, and the scheme is the difference between "401" and "why was my token sent as an
        // unauthenticated string".
        try {
            val entry = JwtStore.get(ctx, name)
            rows.add(ApprovalRow("ISSUER", entry.issuer, ApprovalRow.Style.MONO))
            rows.add(
                ApprovalRow(
                    "SIGNED",
                    "${entry.alg} · valid ${entry.ttlSeconds}s · sent as ${entry.scheme}",
                    ApprovalRow.Style.NORMAL,
                )
            )
        } catch (e: Exception) {
            rows.add(ApprovalRow("CONFIG", "unreadable: ${e.message}", ApprovalRow.Style.WARN))
        }

        // The same file the handler will look up, through the same check — so the name on the card
        // is a name that resolves, or the row says why it does not.
        val path = req.query["path"]
        if (path.isNullOrBlank()) {
            rows.add(ApprovalRow("UPLOAD", "(no file named)", ApprovalRow.Style.WARN))
        } else {
            val checked = runCatching { store.requireName(path) }
            checked.getOrNull()?.let { file ->
                // "Unknown" is not "zero". A provider that does not report a size gets "size
                // unknown", never `0 B`, which reads as a small, safe transfer.
                val entry = runCatching { store.find(file) }.getOrNull()
                val size = when {
                    entry == null -> "not in the granted folder"
                    entry.size <= 0L -> "size unknown"
                    else -> humanSize(entry.size)
                }
                rows.add(ApprovalRow("UPLOAD", file, ApprovalRow.Style.WARN))
                rows.add(ApprovalRow("SIZE", size, ApprovalRow.Style.NORMAL))
            }
            checked.exceptionOrNull()?.let { e ->
                val why = (e as? PluginError)?.message ?: e.message.orEmpty()
                rows.add(ApprovalRow("UPLOAD", path, ApprovalRow.Style.WARN, detail = why))
            }
        }

        val method = runCatching { uploadMethod(req) }.getOrNull() ?: "POST"
        val url = req.query["url"].orEmpty()
        if (url.isBlank()) {
            rows.add(ApprovalRow("TARGET", "$method (no url)", ApprovalRow.Style.MONO))
        } else {
            rows.add(ApprovalRow("TARGET", "$method $url", ApprovalRow.Style.MONO))
            // A PATCH is an ATTACH-or-EDIT, a POST is a CREATE. The human is told which, because the
            // same URL carries both meanings and only one of them makes a new record.
            rows.add(
                ApprovalRow(
                    "VERB",
                    if (method == "POST") "POST — creates or replaces" else "$method — attaches to an existing record",
                    if (method == "POST") ApprovalRow.Style.NORMAL else ApprovalRow.Style.WARN,
                )
            )
            val host = runCatching { URL(url).host }.getOrNull()
            rows.add(
                if (host.isNullOrBlank()) {
                    ApprovalRow("HOST", "unreadable url", ApprovalRow.Style.WARN)
                } else {
                    ApprovalRow(
                        "HOST",
                        host,
                        ApprovalRow.Style.WARN,
                        detail = if (runCatching { hostAllowed(host) }.getOrDefault(false)) {
                            ""
                        } else {
                            "not on this credential's allowlist — the route refuses this"
                        },
                    )
                }
            )
        }

        val field = req.query["field"]?.takeIf { it.isNotBlank() }
        if (field.isNullOrBlank()) {
            rows.add(
                ApprovalRow("AS BODY", "the file is the whole body (raw upload)", ApprovalRow.Style.NORMAL)
            )
        } else {
            rows.add(ApprovalRow("AS PART", field, ApprovalRow.Style.MONO))
        }
        val extras = req.query["fields"]?.takeIf { it.isNotBlank() }
        if (extras != null && field.isNullOrBlank()) {
            rows.add(
                ApprovalRow(
                    "PARTS",
                    "'fields' needs 'field' — the route refuses this",
                    ApprovalRow.Style.WARN,
                )
            )
        }
        if (extras != null && !field.isNullOrBlank()) {
            val names = runCatching { parseFields(extras).map { it.first } }
            names.getOrNull()?.let { list ->
                rows.add(
                    ApprovalRow(
                        "PARTS",
                        if (list.isEmpty()) "(none)" else list.joinToString(", "),
                        ApprovalRow.Style.NORMAL,
                    )
                )
            }
            names.exceptionOrNull()?.let { e ->
                rows.add(ApprovalRow("PARTS", "invalid: ${e.message}", ApprovalRow.Style.WARN))
            }
        }
        rows.add(
            ApprovalRow("TOKEN", "sent as the Authorization: <scheme> header", ApprovalRow.Style.NORMAL)
        )
        return rows
    }

    /** Whether the credential's own allowlist covers [host]. Card-only; the route refuses for real. */
    private fun hostAllowed(host: String): Boolean =
        HostAllowlist.allows(SecretVault.meta(ctx, JwtStore.vaultName(name)).hosts, host)

    private fun humanSize(bytes: Long): String {
        if (bytes < 0) return "size unknown"
        if (bytes < 1024) return "$bytes B"
        val units = listOf("KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble() / 1024.0
        var unit = 0
        while (value >= 1024.0 && unit < units.size - 1) {
            value /= 1024.0
            unit++
        }
        val rounded = Math.round(value * 10.0) / 10.0
        val text = if (rounded == Math.floor(rounded)) rounded.toLong().toString() else rounded.toString()
        return "$text ${units[unit]}"
    }

    /**
     * Refuse an upload that cannot succeed, BEFORE the card.
     *
     * Same checks the handler runs — name, https, allowlist — plus the part-name rule, because a
     * name carrying a CRLF would inject multipart headers, and a request that can only end in
     * `bad_request` must not cost a human a tap.
     */
    private fun validateUpload(req: Req) {
        store.requireName(requireParam(req, "path"))
        val host = requireHttpsHost(requireParam(req, "url"))
        // The verb is checked BEFORE the card: a 405 arrives only after the whole archive is sent,
        // so a request that can never succeed must not cost a tap or 6 MB of transfer.
        val hosts = try {
            SecretVault.meta(ctx, JwtStore.vaultName(name)).hosts
        } catch (e: Exception) {
            throw PluginError("jwt_bad_config", "cannot read '$name' hosts: ${e.message}")
        }
        if (!HostAllowlist.allows(hosts, host)) {
            throw PluginError(
                "host_not_allowed",
                "host '$host' is not allowed for '$name'; add it on the JWT screen"
            )
        }
        MultipartNames.requireToken(req.query["field"]?.takeIf { it.isNotBlank() }, "field")
        req.query["fields"]?.takeIf { it.isNotBlank() }?.let { parseFields(it) }
        uploadMethod(req)

        // A grant is not caller input, but a request that can only end in `no_folder_granted` costs
        // the same tap as any other guaranteed failure.
        try {
            store.root()
        } catch (e: FilesStore.NotGranted) {
            throw PluginError(
                "no_folder_granted",
                "no folder has been granted for uploads. Open the JWT screen and grant " +
                    "${com.mido.phonebridge.core.StmpFolder.PATH}, then retry. Nothing was sent."
            )
        }
        JwtStore.get(ctx, name)
    }

    private fun requireParam(req: Req, key: String): String =
        req.query[key]?.takeIf { it.isNotBlank() }
            ?: throw PluginError("bad_request", "'$key' is required")

    /**
     * The HTTP method an upload is sent with — POST unless the caller names another.
     *
     * **Why this is a parameter and not a constant.** A store splits "new record" from "attach a
     * file to a record that already exists" across two verbs on the SAME url: AMO creates a version
     * with `POST /versions/` and attaches its source with `PATCH /versions/<v>/`. Hard-coding POST
     * made the second call a guaranteed `405 Method POST not allowed` — arriving only after the
     * whole archive had been streamed, which is the worst time to learn the verb is wrong.
     *
     * The whitelist is deliberately three verbs. GET/HEAD carry no body, and DELETE here would be an
     * upload route asking to destroy the thing it was pointed at; both are refused rather than sent.
     */
    private fun uploadMethod(req: Req): String {
        val raw = req.query["method"]?.takeIf { it.isNotBlank() } ?: return "POST"
        val method = raw.trim().uppercase()
        if (method !in UPLOAD_METHODS) {
            throw PluginError(
                "bad_request",
                "'method' must be one of ${UPLOAD_METHODS.joinToString(", ")} (got '$raw')"
            )
        }
        return method
    }

    private fun requireHttpsHost(raw: String): String {
        if (raw.isBlank()) throw PluginError("bad_request", "missing 'url'")
        val parsed = try {
            URL(raw)
        } catch (e: Exception) {
            throw PluginError("bad_request", "url is not parseable: ${e.message}")
        }
        if (parsed.protocol != "https") {
            throw PluginError(
                "bad_request",
                "only https is allowed, got '${parsed.protocol}' — a token over http is a token in the clear"
            )
        }
        return parsed.host.lowercase()
    }

    /** `fields` is a small JSON object of text parts; every part NAME goes through the same rule. */
    private fun parseFields(raw: String): List<Pair<String, String>> {
        val o = try {
            JSONObject(raw)
        } catch (e: Exception) {
            throw PluginError("bad_request", "'fields' must be a JSON object of text parts")
        }
        return o.keys().asSequence()
            .map { MultipartNames.requireToken(it, "fields")!! to o.getString(it) }
            .toList()
    }

    /**
     * Runs only after an approval.
     *
     * **The token is a HEADER here, never a placeholder.** `bodyWithToken` and the broker's `***`
     * exist for a JSON body; an upload's body is the file, so the signature goes in
     * `Authorization: <scheme> <token>` from the entry's own scheme. There is deliberately no
     * caller-supplied `Authorization`: that would decouple the token from the allowlist this route
     * just checked, and the allowlist is the only thing that makes naming a host meaningful.
     */
    private fun upload(req: Req): Resp {
        val entry = JwtStore.get(ctx, name)
        val secret = SecretVault.get(ctx, JwtStore.vaultName(name))
        if (secret.isBlank()) {
            throw PluginError("jwt_bad_secret", "the stored secret for '$name' is empty")
        }
        val token = JwtTokenCache.tokenFor(ctx, name, entry, secret, System.currentTimeMillis())

        val file = store.requireName(requireParam(req, "path"))
        val found = store.find(file)
            ?: throw PluginError(
                "file_not_found",
                "'$file' is not in the granted folder (${com.mido.phonebridge.core.StmpFolder.PATH}). " +
                    "Grant the folder on the JWT screen, or check the name."
            )

        val target = requireParam(req, "url")
        val host = requireHttpsHost(target)
        val hosts = SecretVault.meta(ctx, JwtStore.vaultName(name)).hosts
        if (!HostAllowlist.allows(hosts, host)) {
            throw PluginError(
                "host_not_allowed",
                "host '$host' is not allowed for '$name'; add it on the JWT screen"
            )
        }

        // Sanitised HERE as well as in validateUpload: a part name goes straight into a multipart
        // header line, so the value is checked before the connection exists, not at the write.
        val field = MultipartNames.requireToken(req.query["field"]?.takeIf { it.isNotBlank() }, "field")
        val extras = req.query["fields"]?.takeIf { it.isNotBlank() }
        if (field == null && extras != null) {
            throw PluginError(
                "bad_request",
                "'fields' only makes sense with 'field': raw mode sends the file as the whole body, " +
                    "so there is nowhere for text parts to go"
            )
        }
        val textParts = if (extras != null) parseFields(extras) else emptyList()
        val boundary = if (field != null) {
            "----stmp" + java.util.UUID.randomUUID().toString().replace("-", "")
        } else {
            null
        }

        val conn = (URL(target).openConnection() as HttpURLConnection).apply {
            requestMethod = uploadMethod(req)
            connectTimeout = UPLOAD_CONNECT_TIMEOUT_MS
            readTimeout = UPLOAD_READ_TIMEOUT_MS
            // Never follow a redirect with a signed token attached — the same rule the broker holds
            // for every call, and an upload carries the same credential.
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Authorization", "${entry.scheme} ${token.token}")
            setRequestProperty("Accept", "application/json")
            if (boundary != null) {
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            } else {
                setRequestProperty("Content-Type", "application/octet-stream")
            }
        }

        var sent = 0L
        try {
            conn.outputStream.use { sink ->
                if (boundary != null) {
                    // Text parts FIRST: a provider that reads the file part and then stops parsing
                    // would otherwise never see `channel`/`listed`.
                    for ((k, v) in textParts) {
                        sink.write(
                            "--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n"
                                .toByteArray(StandardCharsets.UTF_8)
                        )
                    }
                    sink.write(
                        (
                            "--$boundary\r\nContent-Disposition: form-data; name=\"$field\"; " +
                                "filename=\"$file\"\r\nContent-Type: application/octet-stream\r\n\r\n"
                            ).toByteArray(StandardCharsets.UTF_8)
                    )
                }

                ctx.contentResolver.openInputStream(found.uri)?.use { input ->
                    val buf = ByteArray(64 * 1024)
                    val source = BufferedInputStream(input)
                    while (true) {
                        val n = source.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        sent += n
                    }
                } ?: throw PluginError("file_not_found", "the provider refused to open '$file'")

                if (boundary != null) {
                    sink.write("\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8))
                }
                sink.flush()
            }

            val status = conn.responseCode
            if (status in 300..399) {
                throw PluginError(
                    "jwt_upload_refused",
                    "the target answered HTTP $status (a redirect), which is refused: following it " +
                        "would send the token to ${conn.getHeaderField("Location") ?: "another host"}"
                )
            }

            val body = (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.let { readBounded(it, MAX_RESPONSE_BYTES) } ?: ""
            val ok = status in 200..299
            if (!ok) Debug.log("jwt '$name': upload of '$file' ($sent bytes) failed HTTP $status")

            val out = JSONObject()
                .put("uploaded", file)
                .put("bytes", sent)
                .put("host", host)
                .put("status", status)
                .put("body", body)
            return Resp(if (ok) 200 else status, out)
        } catch (e: PluginError) {
            throw e
        } catch (e: java.net.SocketTimeoutException) {
            throw PluginError(
                "jwt_upload_timeout",
                "the upload did not finish within ${UPLOAD_READ_TIMEOUT_MS / 1000}s after sending " +
                    "$sent bytes. The file may be partly transferred — check the provider before retrying."
            )
        } catch (e: Exception) {
            throw PluginError(
                "jwt_upload_failed",
                "upload failed after $sent bytes: ${e.javaClass.simpleName}: ${e.message}"
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun readBounded(stream: java.io.InputStream, max: Int): String {
        BufferedInputStream(stream).use { input ->
            val buf = ByteArray(8 * 1024)
            val out = java.io.ByteArrayOutputStream()
            var total = 0
            while (total < max) {
                val n = input.read(buf, 0, minOf(buf.size, max - total))
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
            }
            return out.toString(StandardCharsets.UTF_8.name())
        }
    }

    private companion object {
        /** This plugin's own grant preferences. See the field comment. */
        const val GRANT_PREFS = "jwt_grant"

        const val UPLOAD_CONNECT_TIMEOUT_MS = 20_000
        const val UPLOAD_READ_TIMEOUT_MS = 300_000

        /** AMO's validation report fits; a longer one truncates, so read errors from the body. */
        const val MAX_RESPONSE_BYTES = 64 * 1024

        /**
         * The only verbs an upload may be sent with.
         *
         * GET/HEAD carry no body, and DELETE would be an upload route pointed at destroying what it
         * was given, so both are refused rather than quietly sent.
         */
        val UPLOAD_METHODS = setOf("POST", "PATCH", "PUT")
    }

    override fun status(): PluginStatus {
        val entry = runCatching { JwtStore.get(ctx, name) }.getOrNull()
        return if (entry == null) {
            PluginStatus(
                displayName,
                PluginStatus.State.ERROR,
                "config unreadable — open the JWT screen"
            )
        } else {
            PluginStatus(
                displayName,
                PluginStatus.State.OK,
                "POST /jwt/$name/call · ${entry.alg} · iss ${entry.issuer}"
            )
        }
    }

    // --- handler ------------------------------------------------------------

    /**
     * Runs only after an approval.
     *
     * Order matters here: the config is read, then the secret, then the token. Each failure names
     * itself rather than surfacing later as an upstream 401 — a missing config and a wrong `iss` both
     * end in "unauthorized" at the far end, and that is where the explanation is missing.
     */
    private fun call(req: Req): Resp {
        val entry = JwtStore.get(ctx, name)

        // The vault is open by now: `needsVault` made dispatch unlock before the card. This still
        // throws `secret_locked` if the unlock was declined, which is the right answer.
        val secret = SecretVault.get(ctx, JwtStore.vaultName(name))
        if (secret.isBlank()) {
            throw PluginError("jwt_bad_secret", "the stored secret for '$name' is empty")
        }

        val token = JwtTokenCache.tokenFor(
            ctx, name, entry, secret, System.currentTimeMillis()
        )

        // The bookkeeping body: the caller's own request, with the token available as `***` through
        // the broker's existing placeholder.
        val outbound = bodyWithToken(req.body, token.token, entry.scheme)

        Debug.log(
            "jwt '$name': ${req.body.optString("method", "GET")} " +
                "${req.body.optString("url", "")} (exp ${token.expiresAtSec})"
        )

        // The hosts are the SECRET'S own allowlist — the same list `/secrets` reports and the same
        // one `host_not_allowed` is refused against. A JWT credential with no allowed host can never
        // send its token anywhere, which is the intended default.
        val hosts = SecretVault.meta(ctx, JwtStore.vaultName(name)).hosts
        val result = SecretBroker.call(ctx, token.token, hosts, outbound)

        // State which token was used, without ever including it. A caller debugging a 401 needs to
        // know whether the phone reused a token that expired in flight.
        result.put(
            "jwt",
            JSONObject()
                .put("credential", name)
                .put("issuer", entry.issuer)
                .put("alg", entry.alg)
                .put("issuedAt", token.issuedAtSec)
                .put("expiresAt", token.expiresAtSec)
        )
        return Resp(200, result)
    }

    // --- validation ---------------------------------------------------------

    private fun validate(req: Req) {
        val url = req.body.optString("url", "").trim()
        if (url.isEmpty()) throw PluginError("bad_request", "missing 'url'")

        val parsed = try {
            java.net.URL(url)
        } catch (e: Exception) {
            throw PluginError("bad_request", "url is not parseable: ${e.message}")
        }
        if (parsed.protocol != "https") {
            throw PluginError(
                "bad_request",
                "only https is allowed, got '${parsed.protocol}' — a token over http is a token in the clear"
            )
        }
        val host = parsed.host.lowercase()
        val hosts = try {
            SecretVault.meta(ctx, JwtStore.vaultName(name)).hosts
        } catch (e: Exception) {
            // Metadata is plaintext, so this is not a locked-vault case: the entry itself is wrong.
            throw PluginError("jwt_bad_config", "cannot read '$name' hosts: ${e.message}")
        }
        if (!HostAllowlist.allows(hosts, host)) {
            throw PluginError(
                "host_not_allowed",
                "host '$host' is not allowed for '$name'; add it on the JWT screen"
            )
        }

        // Fail here rather than after the tap: a config that cannot sign is a guaranteed failure, and
        // the human's attention is the scarce resource this whole app is built to protect.
        val entry = JwtStore.get(ctx, name)
        if (!JwtSigners.isSupported(entry.alg)) {
            throw PluginError("jwt_bad_config", "alg '${entry.alg}' is not supported by this build")
        }
    }

    /**
     * The caller's body, with the token made available as `***`.
     *
     * **A placement is chosen once and used everywhere.** If the caller wrote `***` anywhere, the
     * broker's existing substitution handles it and nothing is added — that keeps one rule instead of
     * a second one that could disagree. If they wrote nothing, the token goes into an `Authorization`
     * header in the configured scheme, which is what every JWT API in practice wants and what a
     * caller should not have to spell out.
     */
    private fun bodyWithToken(body: JSONObject, token: String, scheme: String): JSONObject {
        val out = JSONObject(body.toString())
        if (placementOf(body) != Placement.DEFAULT_HEADER) return out

        val headers = out.optJSONObject("headers")?.let { JSONObject(it.toString()) } ?: JSONObject()
        // Never overwrite an Authorization the caller set deliberately; if one is already there the
        // caller has taken responsibility for the placement and this plugin stays out of it.
        if (!headers.has("Authorization")) {
            headers.put("Authorization", "$scheme $token")
        }
        out.put("headers", headers)
        return out
    }

    private fun placementOf(body: JSONObject): Placement {
        val headers = body.optJSONObject("headers")
        if (headers != null) {
            for (k in headers.keys()) {
                if (headers.optString(k, "").contains(SecretBroker.PLACEHOLDER)) return Placement.HEADER
            }
        }
        val query = body.optJSONObject("query")
        if (query != null) {
            for (k in query.keys()) {
                if (query.optString(k, "").contains(SecretBroker.PLACEHOLDER)) return Placement.QUERY
            }
        }
        if (body.optString("body", "").contains(SecretBroker.PLACEHOLDER)) return Placement.BODY
        if (body.optString("url", "").contains(SecretBroker.PLACEHOLDER)) return Placement.QUERY
        return Placement.DEFAULT_HEADER
    }

    private enum class Placement { HEADER, QUERY, BODY, DEFAULT_HEADER }
}

/**
 * `GET /jwt` — every configured credential's non-secret half.
 *
 * **Why this route exists.** A caller needs to know which credential names exist before it can use
 * one, and a wrong guess is `unknown_jwt` — which reads as "the route is broken" rather than "you
 * used a name that is not configured". The same dead end `/secrets` was built to close.
 *
 * **What it returns:** name, issuer, alg, ttl, scheme, docs link and allowed hosts. Not the secret,
 * not a token, and there is no parameter that could ask for either.
 */
class JwtIndexPlugin(private val ctx: Context) : Plugin {

    override val id = "jwt"
    override val displayName = "JWT"

    override fun routes(): List<Route> = listOf(
        Route(
            "GET", "/jwt",
            "List every JWT credential's non-secret configuration",
            Verb.READ,
            // **A tap.** The reply is a map of which accounts this phone can act as: every issuer,
            // every API it may reach. Nothing about diagnosing a broken bridge needs that, and it was
            // quiet by default for `/secrets` before that was corrected — the same reasoning applies
            // one level down.
            minMode = Mode.PARANOID,
        ) { list() }
    )

    override fun status(): PluginStatus {
        val names = try {
            JwtStore.names(ctx)
        } catch (e: Exception) {
            return PluginStatus(
                "JWT",
                PluginStatus.State.ERROR,
                "config unreadable: ${e.message}"
            )
        }
        return if (names.isEmpty()) {
            PluginStatus("JWT", PluginStatus.State.OFF, "no credentials configured")
        } else {
            PluginStatus(
                "JWT",
                PluginStatus.State.OK,
                "${names.size} credential(s): ${names.joinToString(", ")}"
            )
        }
    }

    private fun list(): Resp {
        val names = JwtStore.names(ctx)
        val entries = org.json.JSONArray()
        for (name in names) {
            val entry = try {
                JwtStore.get(ctx, name)
            } catch (e: Exception) {
                // One unreadable record must not hide the rest, but it must not be silently dropped
                // either — it is reported as an entry with an error field so the caller can see it.
                entries.put(
                    JSONObject()
                        .put("name", name)
                        .put("error", e.message ?: "unreadable")
                )
                continue
            }
            val hosts = try {
                SecretVault.meta(ctx, JwtStore.vaultName(name)).hosts
            } catch (e: Exception) {
                emptyList()
            }
            entries.put(
                JSONObject()
                    .put("name", name)
                    .put("issuer", entry.issuer)
                    .put("alg", entry.alg)
                    .put("ttlSeconds", entry.ttlSeconds)
                    .put("scheme", entry.scheme)
                    .put("kid", entry.kid)
                    .put("docs", entry.docs)
                    .put("hosts", org.json.JSONArray(hosts))
                    .put("route", "POST /jwt/$name/call")
            )
        }
        return Resp.ok(JSONObject().put("credentials", entries))
    }
}
