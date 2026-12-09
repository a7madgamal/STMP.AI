# SECRET-ADD-ROUTE-PLAN

**Goal.** One route that lets a caller *offer* a new secret to the phone — and nothing more. It puts
a prefilled add form in front of the human, never touches the value field, and never writes.

**Scope.** Secrets only, for now. The same shape is meant to carry the other credential screens
(SSH, JWT, OAuth) later; those are named at the end so this plan does not pretend to cover them.

**Status.** Agreed 2026-12-09 between Mido and the agent, four decisions taken one at a time. Not
implemented.

---

## The two rules that define the route

Both come from Mido's brief, verbatim:

> *"opens a prefilled add dialogue, BUT NEVER THE SECRET FIELDS! CRITICAL"*
> *"never automatically or silently change config"*

Everything below is a consequence of taking those seriously rather than as a caveat.

| Rule | How it is enforced structurally |
|---|---|
| **Never the secret fields** | The route's request type has **no value field at all**. The parameter list is `name`, `docs`, `key`, `hosts`. A body that carries `value` — or `secret`, `token`, `apiKey`, `password`, `client_secret` — is rejected `400 value_not_accepted`, not ignored, because ignoring it would let a caller believe it was stored. |
| **Never silently change config** | The route **does not write**. Its only side effect is a consent prompt. The single write happens when the human taps SAVE in the form, which is the ordinary UI path with no route involved. |

The proof for these two is a source-scan test (below), not a comment: a future edit that "helpfully"
adds a write to the route fails the build.

---

## Request

```
POST /secrets/add
{ "name": "todoist",
  "docs": "https://developer.todoist.com/api/v1/",
  "key":  "https://app.todoist.com/app/settings/integrations/developer",
  "hosts": ["api.todoist.com"] }
```

**Decisions taken:**

1. **Raw fields only.** No `template` parameter. The compiled `SecretTemplates` table stays a
   phone-side convenience in the picker; a caller states what it wants and every field is validated
   by the same rules the dialog uses. *Mido, 2026-12-09: "raw".*
2. **`name`, `docs`, `key`, `hosts`** — all four, exactly the dialog's fields, so the prefill is a
   one-to-one copy and there is no second shape to keep in step.
3. **Unknown keys are refused** (`400 unknown_field`, listing the offending key). A strict allowlist,
   never a denylist: the point is that a future field cannot be smuggled into a request whose type
   has not been updated.

### Validation, before any prompt is built

- `name` → `SecretRules.requireName` (the vault's own authority; the route does not restate it).
- `docs`, `key` → `SecretRules.requireUrlOrEmpty` (https only, may be empty).
- `hosts` → every entry through `HostAllowlist.requireRule`. **A bad rule must fail before a human
  sees a card**, or the card becomes a way to approve an invalid — or widened — boundary.

---

## Consent: one card, then the form

The route raises an approval card through the ordinary gate, and the card's body is the metadata
that will be prefilled:

```
Add secret from <caller_name>
  name   todoist
  docs   https://developer.todoist.com/api/v1/
  key    https://app.todoist.com/app/settings/integrations/developer
  hosts  api.todoist.com
  ⚠ this widens where 'todoist' may send the credential   ← only when it does
```

Buttons: **OPEN ADD FORM** / DENY. Nothing is written by either.

**Decisions taken:**

4. **The card names the widening; there is no third confirmation.** A host list is the security
   boundary, so a request that adds hosts says so in warning colour on the one card the human is
   already reading. A second "are you sure" after an approved card teaches tapping through dialogs
   without reading — which is the exact failure mode the 0.58.8 and 0.58.9 vault bugs produced, two
   guards each silently swallowing a human action. *Mido, 2026-12-09: "your pick" (recommendation
   accepted).*
5. **The form opens prefilled and unmodified.** Hosts are shown as the card showed them. The human
   may edit anything — the point of the form is that it is a form.
6. **The value field is empty, focused, and ordinary.** Not prefilled, not echoed, not suggested.
   `IMPORTANT_FOR_AUTOFILL_NO`, password input type, exactly as today.

### The gate stays on

**Decision taken:** the route is **gated** like every other route (`WHITELIST`, `Verb.READ`,
`Mode.PARANOID`). *Mido, 2026-12-09: "A".*

The reasoning, recorded because it is arguable: the route writes nothing and returns nothing
sensitive, so it *could* be exempt. But its entire power is a **human interrupt**. Exempt, any
caller on the tailnet could put a form on the screen at a moment of its choosing, with hosts it
chose, and the only thing between that and a stored credential is the human's attention. The gate
makes the intent legible in the same place as every other request: one card, one decision.

Two taps is correct here, not wasteful: *may I show you this form* and *do you want to save it* are
different acts, and the first is the only moment the human sees the hosts before the value field is
already in front of them.

**The card names the caller** (`caller_name`), so a form appearing while something else was expected
is attributable.

---

## Refusals

Every refusal has its own code and its own sentence. No silent no-ops — the 0.58.8 defect was a tap
that produced nothing at all, and this route must not be able to reproduce it.

| Code | HTTP | When | What the human sees |
|---|---|---|---|
| `value_not_accepted` | 400 | body carried a value-ish field | nothing — no card; the reply says so |
| `unknown_field` | 400 | any key outside the allowlist | nothing |
| `bad_request` | 400 | name/url/host fails its rule | nothing; the message names the field and the rule |
| `name_exists` | 409 | the name is already stored | **no card raised.** A card implies "approve to add" and there is nothing to add |
| `vault_locked` | 409 | no data key in memory | the reply names the unlock path; the form cannot save into a locked vault |
| `vault_dead` | 409 | state is `UNRECOVERABLE`, `ORPHANED` or `INVALIDATED` | the reply names the reset path, using `VaultState`'s own copy |
| `prompt_unreachable` | 403 | `PromptSurface.of(...)` returns `NONE` | the `PromptSurface.remedy()` sentence, **before** enqueueing |
| `denied` | 403 | the human tapped DENY, or it timed out | ordinary gate behaviour, unchanged |

`name_exists` is the one that matters day to day: the route is for adding, and Mido's vault will hold
`todoist` after the first use. REFUSE was chosen over a REPLACE mode — *Mido, 2026-12-09: "refuse"* —
because approving a replace means approving a diff between two values, one of which is never
rendered. If replacement is ever wanted it gets its own named route and its own card saying
**"replace the value of 'todoist'"**, not a mode of the add route.

Its reply carries what exists, never the value:

```json
{"ok": false, "error": "name_exists", "name": "todoist",
 "hint": "already stored; edit it on the phone's Secrets screen",
 "existing": {"docs": "...", "key": "...", "hosts": [...], "has_value": true}}
```

---

## Reply

Success is deliberately thin, because the HTTP answer is **not** the truth about whether a secret was
added — the human's SAVE is:

```json
{"ok": true, "opened": true, "name": "todoist"}
```

The card may be approved and the form then cancelled; the reply must not claim otherwise. The
authoritative record is the vault, and the caller can ask `GET /secrets` afterwards.

---

## Security review of the route itself

1. **The value never crosses the wire.** The request type has no place for it, and a body echoing one
   fails closed.
2. **The boundary is validated twice by one authority.** `hosts` is checked by `HostAllowlist` in the
   route, and again by `SecretVault.put` at save time. Same object, so they cannot drift.
3. **No partial writes.** The route never calls `SecretVault.put`. If the form is cancelled, nothing
   happened.
4. **Approval is bound to the payload.** The card is built from the validated request, and the form's
   prefill is generated from the same immutable value — not re-read from the intent in a way that a
   second party could alter between approval and display.
5. **No leak in the refusal path.** `name_exists` returns metadata the `GET /secrets/{name}` route
   already returns under the same gate; it never returns the value or its length.
6. **`FLAG_SECURE` stays.** The form is inside `SecretsActivity`, which already sets it.
7. **A dead vault is a refusal, not a form.** Prefilling a form that cannot save wastes the human's
   attention and looks like a bug; `vault_dead` answers with the reset path instead.

---

## Tests

All pure, on the JVM, per the loop rule.

**`SecretAddRequestTest`** — parsing and validation:
- the four fields parse;
- `value`, `secret`, `token`, `apiKey`, `password`, `clientSecret` → `value_not_accepted` (one case
  each, so a later rename cannot quietly drop one from the set);
- an unknown key → `unknown_field`, and the message names it;
- a name failing `SecretRules.requireName` is refused;
- a non-https `docs`/`key` is refused;
- a host failing `HostAllowlist.requireRule` is refused;
- missing `name` is refused.

**`SecretAddOutcomeTest`** — the decision function
`(request, existingNames, vaultState, promptCapability) → OPEN_FORM | REFUSE(code)`:
- happy path → `OPEN_FORM`;
- name already present → `REFUSE(name_exists)`, **and the test asserts no card would be raised**;
- each of the three dead vault states → its own code;
- `PromptSurface.NONE` → `REFUSE(prompt_unreachable)`.

**`SecretAddRouteSourceTest`** — a source scan (the `BridgeStopSitesTest` technique): the route's file
contains **no** call to `SecretVault.put`, `SecretsActivity.addSecretDialog`'s save path, or any write
API. This is the executable form of *"never silently change config"*, and it is what fails if a later
edit adds a convenience write.

**Widening detection** is its own small pure function — `SecretAdd.widens(requested, existing)` — so
the warning text on the card is decided by a tested rule, not by string-building in the UI.

**The smoke test** gains one check after this ships: a real `POST /secrets/add` with a disposable
name, card approved, form shows the name and hosts with an **empty** value field, cancel, then
`GET /secrets` proves nothing was added. That last assertion is the whole point of the check.

---

## UX

- **One card, three to four facts, two buttons.** Same visual language as every other approval.
- **The form is the existing dialog**, not a new one. It already has the template picker, the host
  field, the passwordInputType value field and the `showSecure` wrapper; the route only changes what
  it is prefilled with.
- **After SAVE**: toast `added 'todoist'`, the row appears in the list, `GET /secrets` shows it. After
  CANCEL: nothing, and no toast claiming anything happened.
- **A caller that gets `name_exists`** is told to edit on the phone; the form is not shown.

---

## What this deliberately does not do

- **No replace, no edit.** Its own route, if ever wanted, with its own card.
- **No template parameter.** *Mido, 2026-12-09: "raw".*
- **No value, in any encoding.** Not base64, not hex, not multipart.
- **No write, even a "safe" one.** Even the metadata lives only in an intent until the human saves.
- **Not gate-exempt.** *Mido, 2026-12-09: "A".*

## Generalising later (not this plan)

SSH, JWT and OAuth have the same shape — a form the human must complete, with a credential the route
must never carry — and the same two rules apply. The part that generalises is *"a route that raises a
prefilled form and refuses to write"*, so the extraction should happen on the second screen, not the
first. Doing it now would be one adapter for one caller.

`CONTRACT_VERSION` moves when the route ships: a new route is a new contract, and `HelpContractTest`
pins the route set. The version must be bumped in the same commit as the route, or that guard fails —
as designed.
