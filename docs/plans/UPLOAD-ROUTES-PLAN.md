# Uploads — one card per route, and a JWT upload

Two upload routes end up on the phone: the OAuth credential one that exists, and a JWT one that
does not yet. They look identical from outside — "send this file to this host with a credential" —
and they are not, in one place that matters: **which allowlist decides where the bytes may go.**

The first half of this document is done (`0407095`). The second is the change this plan exists for.

---

## The defect that made this a plan

`/oauth/{name}/upload` shipped with the **call** card. `describeRows` is per-plugin and both OAuth
routes shared one override, so the upload inherited a builder that reads its target from
`req.body.optString("url")` — and an upload's body is the file, with `url` a query parameter.

What the human approved (Mido, 2026-11-25, a 4.7 MB Chrome upload carrying a live bearer):

```
TARGET   GET (no url)
```

Three separate lies in one row. The verb is `POST` — the route decides it and no caller can change
it. `(no url)` means the card never named a destination. And `URL("(no url)")` throws, so the
`HOST` row that exists specifically for this case was dropped by a `runCatching`, without a trace.

Nothing named the file or its size either, while `files` has shown both since 2026-10-21 — so the
one card where bytes leave the phone was the one card that hid what was leaving.

## Why it was allowed to happen

`rowsFor(req, reads, writes)` (`Plugin.kt:616`) is already per-route: a map keyed on
`METHOD /template`, an explicit entry winning over the read default, and a throw for an undeclared
write. Both plugins bypassed it with a single `describeRows` override — a shortcut that is correct
while a plugin has one route and silently wrong when it gains a second.

**Decision: no `Route.rows` field.** The interface-level fix would have touched dispatch,
`pluginRows`, and every plugin, to get the result one branch on the route template gets. The rule
that replaces the field is the one in the comment that already exists: a plugin with two routes
whose writers differ **branches on `req.path`**, and the branch is on the route TEMPLATE
(`/oauth/{name}/upload`), because that is the route's identity — the concrete path is per-request.

## What the upload card shows now

| Row | Source | Why it is a lie if wrong |
|---|---|---|
| `CREDENTIAL` | plugin `name` | which secret is spent |
| `UPLOAD` | `store.requireName(path)` | a name that does not resolve must say so |
| `SIZE` | `store.find(file).size` | `0` means "not reported" as often as "empty" |
| `TARGET` | `POST` + query `url` | the verb and the destination, both stated |
| `HOST` | `URL(url).host` | annotated when off the credential's own allowlist |
| `AS PART` / `AS BODY` | query `field` | multipart vs raw decides whether the file is the whole body |
| `PARTS` | query `fields` keys | a caller-chosen part was previously invisible |
| `TOKEN` | constant | the bearer is what makes this card expensive |

`SIZE` follows the rule `files` learned on device: **"unknown" is not "zero".** Six cards once
said a 43 MB APK was 0 bytes, which reads as a small, safe transfer.

## Two more defects fixed with it, for unrelated reasons

- **The body was buffered.** The route set `auditRequestBody = false` and `auditResponseBody =
  false` — both about leakage — and its own comment claimed the body was "never buffered (a 200 MiB
  body in a String is an OOM)". `streamsRequest` was never set, so dispatch called `readRawBody`
  and did exactly that, pre-gate. `files` carries both flag families for two unrelated reasons;
  this route now does too. **A comment is not a flag.**
- **`field` and every key of `fields` were written verbatim into a multipart header.**
  `Content-Disposition: form-data; name="${k}"` with a caller-chosen `k` is a header-injection
  point: `\r\n` ends the block and starts a part of the caller's choosing, a bare `"` closes the
  quoted string. Whitelisted to `[A-Za-z0-9_.-]`, checked **pre-gate** so a refused name costs no
  tap. A whitelist rather than escaping, because RFC 2046 permits nothing else in a field name —
  there is no legitimate value being refused.

`MultipartNames` is a pure object in its own file, so the boundary is unit-tested without a
`Context`: 11 cases, and every accept case is also a leak test.

---

## The JWT upload route (`/jwt/{name}/upload`) — NOT BUILT

### Why a new route rather than a caller-supplied header on the existing one

The tempting minimal change is to let the caller send `headers` on the OAuth upload and pass a JWT
there. **Refused, and this is the reason the plan exists:** a caller-supplied `Authorization` on a
route decouples the credential from the allowlist. The allowlist is checked against the credential
the route was called on, so a header naming a different token turns the check into a formality over
the wrong host set. On `/jwt/{name}/upload` the signed token and the allowed hosts come from the
same vault entry, and that property is not expressible if the caller supplies either.

`/oauth/{name}/upload` sets its `Authorization` unconditionally (`OauthPlugin.kt:283`), so this is
a constraint on the new route, not a defect in the old one.

### Shape

```kotlin
Route(
    "POST", "/jwt/$name/upload",
    "Upload a file as the '$name' JWT credential",
    Verb.WRITE,                    // the route decides the method; no verbFor
    params = listOf(path, url, field?, fields?),
    streamsRequest = true,         // memory, not leakage
    auditRequestBody = false,      // leakage, not memory
    auditResponseBody = false,     // an upload's reply is the provider's, not ours
    aiSummary = false,             // a 4.7 MB body has no useful summary
    validate = { req -> validateUpload(req) },
    needsVault = true,             // locked vault = fingerprint prompt, not a post-approval refusal
) { req -> upload(req) }
```

- **Hosts come from the JWT credential's own vault meta** (`JwtPlugin.kt:202`), through the same
  `HostAllowlist.allows` check `/jwt/{name}/call` uses. Not the OAuth list, not the secret broker's.
- **`store.requireName(path)`** (`FilesStore.kt:219`) blocks `/`, `\`, `.`, `..`. Reused, not
  re-implemented.
- **The grant is the JWT plugin's own**, the way the OAuth plugin keeps its own
  (`GRANT_PREFS = "oauth_grant"`) — a shared one makes turning one plugin off break the other.
- **Token in a header, never a placeholder.** `bodyWithToken` and the broker placeholder exist for
  a JSON body. An upload's body is the file, so the token goes in
  `Authorization: <scheme> <token>` from the entry's own `scheme` field, and the card says so.
- **Card rows**: `CREDENTIAL`, `UPLOAD`, `SIZE`, `TARGET POST <url>`, `HOST`, `AS PART`/`AS BODY`,
  `PARTS`, plus the JWT-specific `ISSUER` and `SIGNED` (`alg · valid <ttl>s · sent as <scheme>`) —
  the two facts that make a signed request judgeable.
- **No `Authorization` from the caller.** If it is ever wanted, it is a different plan.

### Constraint carried over, not solved

`MAX_RESPONSE_BYTES = 64 KiB` and `UPLOAD_READ_TIMEOUT_MS = 300_000`. 4.7 MB is nothing against the
timeout, but AMO's validation report is the reply, and a long one truncates. **Read errors from the
body before treating a 200 as clean** — a truncated report is a validation failure nobody sees.

### Why now

A Firefox/AMO run needs exactly two byte-carrying calls, and the AMO step has no OAuth credential to
ride on. The JWT route is the minimal thing that makes the run possible without loosening the
allowlist invariant that everything else here depends on.
