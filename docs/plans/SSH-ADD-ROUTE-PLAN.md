# SSH-ADD-ROUTE-PLAN

**Goal.** The same shape as `POST /secrets/add`, for SSH connections: a caller may *offer* a
connection — name, host, user, port, description — and the phone opens a prefilled form. It never
creates anything itself, never sees key material, and cannot exist outside a fingerprint.

**Status.** Written 2026-12-13. A = prefill everything, agreed; **"never automatically added, and my
fingerprint regardless of gate settings"** is the owner's requirement and the reason for §4, which is
the part that is not a copy of the secrets route.

---

## The rules, and where each one is enforced

| Rule | Enforced by |
|---|---|
| **Never added automatically** | The route contains no write. The only write is `generate key` in `SshActivity`'s dialog, on a human tap. A source-scan test fails the build if a write appears in the route. |
| **Never editable by anyone, even with grep and a session** | `/ssh/add` is refused unless `SecretsActivity.PromptGuard` / `SecretVault.isUnlocked()` semantics hold — see §4: no vault, no route. |
| **Fingerprint regardless of gate settings** | `Route.requiresBiometric = true`, an ABSOLUTE floor, and `exceptionOfferFor` returns null. §4. |
| **No key material on the wire** | The request has no key field, and `privateKey`, `key`, `pem`, `identity`, `passphrase`, `password`, `secret` are refused by name. |
| **A host cannot be snuck in with a benign description** | The card puts **host and user first**, description after, labelled as the caller's words. §5. |

---

## §1 Request

```
POST /ssh/add
{ "name": "evox2",
  "host": "100.99.67.14",
  "user": "ahmed",
  "port": 22,
  "description": "The house NUC — LAN-only jobs, backups, local deploys." }
```

| field | rule |
|---|---|
| `name` | `[a-z0-9][a-z0-9_-]{0,48}` — the dialog's own regex, lowercased, so a name accepted here is accepted there |
| `host` | required, non-blank; **never resolved or contacted** by the route |
| `user` | required, non-blank |
| `port` | optional, default 22, `1..65535` |
| `description` | optional, `<= SshConnection.MAX_DESCRIPTION` (500) |

**Refused by name, pre-gate (no tap spent):**

- `key_not_accepted` — body carries `privateKey`, `key`, `pem`, `identity`, `identityFile`,
  `passphrase`, `password`, `secret`. This is the important refusal: a caller that could supply a
  key would be installing **its own** credential on the phone, which inverts the whole design.
- `unknown_field` — anything outside the five.
- `bad_request` — name/host/user/port/description fail their rule, with the message naming the field
  and the rule.
- **`host_key_not_accepted`** — the body carries `hostKeyFingerprint` or `trustHostKey`. A caller that
  could propose the pin would defeat trust-on-first-use entirely; this is refused explicitly rather
  than left to `unknown_field`, so the reason is visible in the log.

---

## §2 What the route does, and only

One gated card. On OPEN: `SshActivity` with `ACTION_ADD_PREFILLED` and five extras. The existing
dialog opens prefilled, **name visible, editable and focused** — the 0.59.1 rule, learned the hard way
on the secrets form: a disabled name field delivers the caller's name as a silent default.

`generate key` then creates the keypair **on the phone**, stores the connection, and posts the public
key for copying. That is the only write in the whole path, and it is a human tap in a dialog that the
route has no code in.

**The key is generated, never offered.** There is no field to paste a private key into, in the route
or in the prefilled branch of the dialog. A prefilled form must not become a way to *import* a key
either — if key import is ever wanted, it is its own route with its own card, not a mode of this one.

---

## §3 Refusals after the card

Same codes and the same sentences as `/secrets/add`, because two recipes for the same word is how two
routes drift apart:

| code | when |
|---|---|
| `name_exists` (409) | `ssh-<name>` is already in the vault. **No card is raised.** |
| `vault_dead` (409) | `UNRECOVERABLE`, `ORPHANED` or `INVALIDATED` — the form could not save |
| `vault_locked` (409) | no data key in memory |
| `prompt_unreachable` (403) | `PromptSurface` says this phone cannot raise a card, checked before enqueueing |

Reply on success: `{"ok":true,"opened":true,"name":"evox2"}` — deliberately silent about whether a
connection was created, because the HTTP answer is not the truth. `GET /help`'s `sshConnections` is.

---

## §4 The part Mido asked for: never automatic, always a fingerprint

**"A, just make sure it can never be automatically added and request my fingerprint regardless of
gate settings."**

The current gate would not honour that on its own, in three separate ways. Each needs its own fix,
because each is a different mechanism:

### 4a. A route cannot currently demand biometrics

`BridgeService` computes `requiresBiometric = mode == Mode.PARANOID && policy.fingerprintForModals`.
So the fingerprint is a **global preference** which any caller benefits from and which the human can
switch off in the same breath as switching it off for everything.

**Fix:** a new `Route.requiresBiometric: Boolean = false`, an ABSOLUTE floor, added to the same place
`GateFloor` is applied:

```kotlin
val requiresBiometric = resolved.route.requiresBiometric ||
    (mode == Mode.PARANOID && policy.fingerprintForModals)
```

`/ssh/add` sets it true. The `Route` field is documented as "this route cannot be approved without a
live finger, whatever the preference says" — so the pattern is reusable if a future route needs the
same guarantee, and it never needs editing in `BridgeService` again.

### 4b. An EXCEPTION rule could otherwise silence it later

`ApprovalGate.exceptionOfferFor` returns an `ExceptionOffer` under `WHITELIST`, and the human can tap
"USE CARD FROM NOW ON" — which writes a rule making this `plugin × verb` DONT_DISTURB forever. That
rule would then let a *future* `/ssh/add` card be approved on a plain tap.

**Fix:** `exceptionOfferFor` returns `null` when `route.requiresBiometric`. The reasoning belongs in
the code next to the existing `needsPassword` guard, which does exactly this for the same class of
reason: an exception tap carries no finger, so offering it on a route that requires one would let one
tap approve with nothing.

### 4c. No fingerprint enrolled means no route, not a soft tap

`ApprovalActivity` sets `biometricBlocked` and never enables APPROVE when the prompt is unusable — so
without this decision a phone with no enrolled finger would answer `approval_timeout` on every call,
which reads as "nobody answered" when the truth is "this route can never be approved here".

**Fix, decided before the card is built:**

```
if route.requiresBiometric && Fingerprint.status(ctx) is Unusable
    -> PluginError("biometric_required", "...enrol a fingerprint; this route cannot be approved on a tap")
```

New code `biometric_required`, `403`, class `caller`, meaning: *"This route can only be approved with
a fingerprint, and none is enrolled on this phone."* Classified and tested like every other code, so
it cannot answer 500.

### 4d. "Never automatically added" — the policy floor

`minMode = Mode.PARANOID` already forces a modal even under `DONT_DISTURB`, and `GateFloor` guarantees
the floor only ever raises. Combined with 4a, an autonomy rule (if one is ever added for `ssh/add`)
still lands on a modal that demands a finger. **That is the enforcement of "never automatically":**
there is no code path in which this route's handler runs unattended, and the source scan keeps a write
out of it entirely.

---

## §5 The card

```
Add SSH connection from <caller_name>

  host          100.99.67.14:22
  user          ahmed
  name          evox2
  ─────────────────────────────
  the caller says:  The house NUC — LAN-only jobs, backups, local deploys.

⚠ this creates a NEW credential on this phone
```

Three decisions in that layout:

1. **Host and user come first.** They are what the connection will actually do; a description is
   prose written by whoever is asking, and a paragraph at the top can make a hostile target read as
   friendly.
2. **The description is labelled as the caller's words**, not merged into the app's own voice.
3. **A warning line, always** — including when the host happens to be one you already use. The form
   generates a *new keypair*; an approval here is not "edit", it is "install a credential".

The fingerprint appears in the card's own chrome (`requiresBiometric`), so the human knows before
tapping that a finger will be needed.

---

## §6 UX of the form

- **Prefilled:** name, host, user, port, description. All five editable. Name focused.
- **Not prefilled, because they do not exist yet:** the private key — it is generated on `generate
  key`.
- **After saving:** `copyPublicKey` runs, as it already does. The connection is useless until the
  human installs the public key on the target, so that is the one useful next step and the screen
  already offers it.
- **Cancel:** nothing, no toast, no write — and the route has already answered `{"opened":true}`, so
  the caller cannot mistake a cancel for a create. `GET /help`'s `sshConnections` is the answer.
- **A locked vault** is answered by the screen's own honest line, not a dialog that cannot save.

---

## §7 Security review

1. **No key material in either direction.** Not in the request, not in the reply, not in an extra,
   not in the audit.
2. **No pin offered by a caller** — `host_key_not_accepted`.
3. **No host contacted by the route.** Resolution and the first connection happen only after the
   human generates a key and a call is later approved, so `POST /ssh/add` cannot be used as a network
   probe or a timing oracle.
4. **The caller allowlist is still the outer door.** It runs before routing, so an unverified address
   is refused before `/ssh/add` is even resolved.
5. **The audit records the request without the description.** `auditRequestBody = false` — the same
   reasoning as `/secrets/add`: the payload is the caller's proposal, and an undescribed proposal
   should not be re-readable from an append-only log. The record keeps caller, name, host and outcome.
6. **A `requiresBiometric` route cannot be weakened by a rule, an exception tap, or a preference** —
   4a/4b/4c together. That is the whole security property, and it is three tests, not one.

---

## §8 Tests

**`SshAddRequestTest`** (Robolectric for `org.json`)
- the five fields parse; port defaults to 22
- each of `privateKey`, `key`, `pem`, `identity`, `identityFile`, `passphrase`, `password`, `secret`
  → `key_not_accepted`, one case each
- `hostKeyFingerprint`, `trustHostKey` → `host_key_not_accepted`
- unknown field → `unknown_field`, named
- name regex, blank host, blank user, port out of range, description over the bound → `bad_request`

**`SshAddTest`** — the pure decision:
- happy path → `OpenForm`
- existing name → `Refuse(name_exists)` and **no card**
- each dead vault state → its own code
- unreachable prompt → `Refuse(prompt_unreachable)`

**`GateFloorTest` additions** — `requiresBiometric` is not a `Mode`, so it gets its own assertions:
- a route with `requiresBiometric` and `DONT_DISTURB` resolved → biometric still required
- `exceptionOfferFor` returns null for a `requiresBiometric` route under `WHITELIST`
- (source-scan) `SshAddPlugin` contains no `SecretVault.put`, no `SshKeygen.generate`, no
  `privateKey` extra

**`ErrorCodesTest`** — `biometric_required`, `key_not_accepted`, `host_key_not_accepted` classified
with meanings, so none can answer 500.

---

## §9 What this deliberately does not do

- **No key import.** A prefilled form must not become a way to move a private key onto the phone.
- **No pin.** Trust-on-first-use stays a first-*connection* event.
- **No connection test pre-approval.** The route contacts nothing.
- **No automatic creation, ever.** §4d.
- **No bulk.** One name per request; a caller cannot offer ten connections in one card.

## §10 Contract

`CONTRACT_VERSION` 11 → 12 with `POST /ssh/add` pinned in `PINNED_ROUTES`. `HelpPlugin` gains the
route description including the sentence *"requires a fingerprint regardless of gate settings"*, so a
caller knows before it asks.
