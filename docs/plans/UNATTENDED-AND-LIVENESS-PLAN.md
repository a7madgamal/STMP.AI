# Unattended requests: a visible path, and a status that cannot lie

Two defects found by one symptom: on a locked phone, every call answered
`403 denied — gate unavailable: screen off or device locked`, and the app's own
screen said the server was green.

Both are real. Neither explains the other, which is why they are separate sections.

---

## 1. The gate has no path for a human who is not looking

`BridgeService.kt:1584` checks attendance **before** anything is drawn:

```
val attended = isAttended(ctx)
if (!attended && !unattendedAllowed(mode, SecretVault.isUnlocked())) {
    → 403 "gate unavailable: screen off or device locked"
}
```

`unattendedAllowed` (`policy/Attendance.kt:67`) answers `false` for `PARANOID` in every
case, and for `DONT_DISTURB` whenever the vault is shut. So with the vault shut and nobody
at the screen the request is refused outright.

**The vault prompt cannot rescue it.** `VaultUnlockGate.awaitUnlock` runs in the
`needsVault` branch ABOVE that check, and `VaultUnlockActivity` opens a `BiometricPrompt`
— which does not display over a locked keyguard. Even if the order were reversed, the
prompt would fail silently and the request would still be refused.

**What the human sees: nothing.** No card, no notification, no sound. The only trace is a
`403` in a response that a scheduled caller collects and forgets. That is the defect: the
app has a rule that unattended work needs the vault open, and no way to tell a human that
an unattended request is waiting on exactly that.

### The fix: a doorbell, not a prompt

One notification when an unattended request is refused for an unlockable reason:

- **Title** `STMP has a request waiting`, **text** e.g. `Unlock to review: POST
  /secrets/todoist/call`. The endpoint is already on the audit record and is the one fact
  that makes the bell actionable; no payload, no secret, no body.
- **Tapping it opens `VaultUnlockActivity`.** The prompt then works, because the human is
  present by definition.
- **Deduplicated, one at a time.** A polling caller must not fill the tray; the same
  `askOnce`-style guard `FolderGrant` uses.
- **It approves nothing.** It is a doorbell. A tap opens the existing screen; the request
  still goes through its normal gate afterwards, unchanged.

Which refusals ring: every case where an unlock WOULD have changed the answer, i.e.
`needsVault && !vaultUnlocked` in either mode. A `PARANOID` refusal with the vault ALREADY
open still rings nothing — there is no door to unlock, and a bell would be a lie.

### Tests first (they must fail before the fix)

`AttendanceBellTest`, pure, on `VaultNeed` / the bell decision:

1. unattended + vault shut + needsVault → RING.
2. unattended + vault shut + no vault needed → SILENT (nothing to unlock).
3. unattended + vault open + PARANOID → SILENT (the mode is the obstacle, not the door).
4. attended + vault shut → SILENT (the normal card is the path).
5. the bell text never contains the request body.

Test 1 fails today because there is no such decision at all, which is the point: the test
defines the missing behaviour before the code exists.

## 2. A green status that was never verified

`isVerifiedAlive()` (`BridgeService.kt:221`) returns `true` when `lastProbeAtMs == 0L` —
"no probe yet, trust the bind". It is also seeded `true` right after a successful bind
(`:420`). So a service that has bound and then lost its address (interface change, tailnet
drop, a bind to an address the network no longer has) can keep showing green **without a
single successful connect**, because nothing invalidates the seed when the address changes.

Found in the wild: phone reachable over Tailscale (`tailscale status` shows the device
`active; direct`), `100.66.66.102:8787` and `:22` both `Connection refused`, app showing
green.

### The fix: green requires a real connect, and the address must still exist

- **`isVerifiedAlive()` returns `false` when no probe has ever succeeded** — "we have not
  checked" is not "it works".
- **A rebind clears the seed**, so the old address's success cannot vouch for the new one.
- The phone-side status shows three states: `verifying` / `serving` / `not answering`, with
  the address and the age of the last probe.

### Tests first

`BridgeLivenessTest`, pure over the state machine (no sockets — the probe itself is
`probe()`'s job and is already exercised on device):

1. bound, no probe ever → `verifying`, NOT `serving`.
2. bound, probe ok 10s ago → `serving`.
3. probe failed 5s ago → `not answering`.
4. probe ok, then 4 intervals pass with no probe → `not answering` (the watchdog is dead;
   do not claim health on old evidence).
5. rebind after a success → back to `verifying`, not `serving`.

Tests 1 and 2 fail today (1 because `true` is returned, 2 because there is no such state).

---

## Order of work

1. Write both test files. Run them. Record which cases fail — that is the evidence the
   defects are real, and it is what the commits are built on.
2. Fix the liveness state machine (smaller, no Android surface).
3. Fix the bell, and prove it on the phone with the screen locked.
4. Only then re-check the bridge being unreachable — it may simply have been the phone
   asleep, but a status that can say `not answering` is what makes that diagnosable
   instead of a guess.

## What this deliberately does not do

- **No unattended approval.** The bell unlocks a door; it never stands in for a human.
- **No wake-lock, no always-on screen.** The phone sleeping is legitimate.
- **No `fullScreenIntent`.** It is the wrong tool for "look at this later" and it is
  permission-gated anyway; a notification the human can tap is honest.
