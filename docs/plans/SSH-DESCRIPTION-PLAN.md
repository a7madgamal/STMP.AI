# SSH connections get a description

A connection name is a label (`evox2`, `bluehost`). It says nothing about **what that machine is**
or **when an agent should reach for it**, so every caller has to be told out of band — and a wrong
choice costs an approval tap on the phone for a command sent to the wrong box.

One optional field: a human-written description, shown wherever a connection is listed or named.

---

## 1. Where the field lives

`SshConnection` (`plugins/ssh/SshConnection.kt`) gains:

```kotlin
val description: String = ""     // optional; "" means "not described"
```

**Default, not nullable.** Every existing stored connection was written without it, and
`fromJson` already refuses to invent a guess for a missing field — but a description genuinely has
no value to guess: absent means "the human has not said", which is `""`. Null would add a second
way to say the same thing and a second branch on every reader.

**Read with the same null-safe helper the fingerprint uses.** `jsonStringOrNull` exists because
Android's `optString` turns a JSON null into the literal `"null"` (see the comment above it). A
description goes through the same helper, so an entry written by a future build with a JSON null
cannot come back as the word "null" on a card.

**Bounded on write, not on read.** `MAX_DESCRIPTION = 500` characters, refused pre-save with a
message that says the limit — a description is read on a modal, and an unbounded string is a way to
push the target rows off the screen. Existing entries over the limit (impossible today) are read
as-is rather than rejected: a stored value is data, not input.

**The name is NOT the description.** The vault entry name stays `ssh-<user>@<host>`-derived and the
route segment stays `[a-z0-9_-]` — this field changes nothing about addressing, so no route path,
no vault name, and no policy rule key moves.

## 2. Where it is exposed

Every place a connection is listed or named, and nothing else. The rule from the approval-card work
applies: the human and the caller should both be able to answer "which machine is this?" from the
artefact in front of them.

| Surface | Today | Change |
|---|---|---|
| `GET /help` → `sshConnections[]` | a bare array of names | array of objects `{name, description}`; a caller that only needs the name reads `name` |
| `GET /debug` → policy/ssh summary | names | names + description where a connection is named |
| Approval card (`/ssh/{name}` and `/ssh/{name}/detach`) | CREDENTIAL / HOST / COMMAND rows | a `MACHINE` row with the description, **above** the command, omitted when empty |
| Card for `/ssh/job/{id}` | job id + output | description of the connection the job ran on |
| `SshActivity` list | name, user@host:port | the description under the name, muted; empty description shows nothing rather than a placeholder |
| `SshActivity` add/edit dialog | name/host/port/user | a multiline "What is this machine? When should it be used?" field, optional |

**`/help` changes shape.** `sshConnections` goes from `["evox2", "bluehost"]` to
`[{"name":"evox2","description":"The house NUC…"}]`. That is a breaking change for any caller that
consumed the array of strings, so:

- **`contractVersion` 9 → 10**, which is what that number exists for — a caller's cached
  understanding is now incomplete.
- `HelpContractTest`'s pinned route set does not change (no route added), but a shape assertion is
  added for this key so a future edit cannot silently revert it to strings.

## 3. What the description can and cannot do

- **It never affects authorisation.** The host allowlist, the pinned fingerprint and the vault key
  are untouched. A description that says "safe to delete anything" grants nothing.
- **It is not parsed.** No URLs, no `use-when=` syntax, no machine-readable claims. It is prose for
  a human and for a model reading the same string; inventing a grammar here would be a second
  contract to keep in step for no gain.
- **It is plaintext, in the vault's meta index** — the same place as `hosts`, `docs` and `key`, and
  for the same reason: the caller must be able to read it while the vault is shut. That is
  deliberate: it describes a machine, and it must never be used to describe a secret.

## 4. Tests first

`SshDescriptionTest`, pure, on the model and the card rows:

1. `fromJson` on a stored entry with no `description` → `""` (not null, not an exception).
2. round-trip: description survives `toJson` → `fromJson` unchanged.
3. a stored JSON `null` description → `""`, never the string `"null"` (the fingerprint's bug,
   pre-empted).
4. `""` and blank are the same thing: `"   "` reads back as `""`.
5. a description over `MAX_DESCRIPTION` is refused on write, and the message names the limit.
6. the card omits the `MACHINE` row entirely when the description is blank — an empty row is a bug
   that survives every test that only checks non-empty cases.
7. the card's `MACHINE` row comes before the `COMMAND` row.
8. `/help`'s `sshConnections` is an array of objects with `name` present for every entry, even when
   the description is blank.

Cases 1, 6, 7 and 8 fail on today's code.

## 5. Order of work

1. Model: field, default, `fromJson`/`toJson`, limit constant. Tests 1–5.
2. Card rows for all three SSH routes. Tests 6–7.
3. `/help` shape + `contractVersion` 10 + the pinned assertion. Test 8.
4. `SshActivity` list + dialog field.
5. One build, one handover; then a real `/ssh/evox2` call to see the description on the card.

## Open question for the human

**Should the description be editable on an existing connection, or only at creation?** The SSH
screen has no "edit" action today — a connection is created, and a key may be rotated. Adding the
field to the create dialog is the minimum; editing means a new sheet and a rewrite of the stored
JSON. I would add editing, because a description that cannot be corrected is worse than none — but
it is extra surface, so it is your call.
