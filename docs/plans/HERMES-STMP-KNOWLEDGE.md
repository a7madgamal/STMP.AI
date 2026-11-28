# hermes-stmp — what survives the topic

The Hermes-plugin topic is being closed. This is everything about **the plugin repo** that would
otherwise have to be rediscovered: the repo's shape, the rules that produced it, the traps that cost
time, and the release loop. The contest (hackathon entry, demo, Typeform, ranking) is deliberately
excluded — it is over.

Source of truth is the repo itself at `/home/openclaw/src/hermes-stmp`; where this file and the
repo disagree, the repo wins.

---

## 1. What it is

`a7madgamal/hermes-stmp` — a Hermes plugin named **`stmp`**, MIT, public. It turns an Android phone
running STMP into an agent's hands: Gmail, Calendar, Drive, contacts, notifications, secrets, SSH,
audio. Every gated call waits for a human approval **on the phone**, and no credential is ever
stored on the machine running Hermes — `requires_env: []`, because there is nothing to read.

**The contract is the product.** The repo describes what any STMP instance does, never one
instance: no IP, no device name, no email, no personal path, no connection name in the README,
manifest, tool descriptions, or tests. Instance values live only in user config (`base_url`,
`caller_name`). That rule is what makes it publishable rather than "a plugin for my phone".

## 2. Layout

```
plugin.yaml          name: stmp · version 0.1.2 · manifest_version 2 · api_version 1 · MIT
                     requires_hermes ">=0.23.0" · requires_env [] · provides_tools: 13
contract.json        contract_version 4 · route_count 37 · exempt 2 · tools 13 · source
stmp/
  bridge.py          the HTTP client (stdlib only, hard timeout > approval window)
  dispatch.py        the dispatch table — GENERATED, "do not edit" header
  errors.py          bridge answer → next step (see §6)
  handlers.py        per-tool action handling
  schema.py          tool schemas the model reads
  snapshot.py        the device capabilities snapshot (§7)
  paths.py           plugin_data_dir handling
tools/
  sync_contract.py   HelpContractTest.kt → contract.json (allowlisted fields only)
  generate.py        contract.json → stmp/dispatch.py
  catalog-pin.sh     writes the two-line catalog bump branch in hermes-agent
tests/               55 tests, no network: stub_bridge.py + support.py
skills/              the bundled skill (points at the snapshot as authoritative)
```

## 3. The 13 tools, frozen

One tool per STMP **plugin class**, with `action` selecting the route inside. `plugin.yaml`'s
`provides_tools` and `register()` list the same 13, so `validate` cannot disagree.

`stmp_audio · stmp_calendar · stmp_contacts · stmp_debug · stmp_drive · stmp_gmail · stmp_help ·
stmp_logs · stmp_notifications · stmp_probe · stmp_secrets · stmp_ssh · stmp_tts`

Two deliberate exclusions:
- **`google`** — zero routes of its own, nothing to call.
- **Per-secret plugins** (`bluehost`, `todoist`, …) — their id **is** a stored secret name, so a
  tool each would publish the owner's vault. Collapsed into `stmp_secrets`, which reads
  `GET /secrets` at run time and reports a missing entry as "configure it on the device", never as
  what is already configured.

**`stmp_tts` and `stmp_audio` are the only gate-exempt routes** (`POST /tts`, `POST /audio/{cue}`):
they run with no modal and no human. That is disclosed in the descriptions rather than hidden.

## 4. The contract is generated FROM THE TEST, not from the app

This is the decision that made everything else work, and it is not obvious:

- **Not from `/help`** — runtime truth is not build truth.
- **Not a source scan** — a regex over the Kotlin recovers only 28 of 38 routes, because the 8
  Drive routes go through a helper and live in `DriveRouteFlags.kt`.
- **From `HelpContractTest.kt`** in STMP.AI: `CONTRACT_VERSION`, `PINNED_ROUTES`, and the exempt
  list. That file is already hand-maintained and test-enforced — STMP's CI emits no artifact at
  all, so there is no other honest source.

`tools/sync_contract.py` parses those literals into `contract.json`; `tools/generate.py` writes
`stmp/dispatch.py` with a "generated, do not edit" header. Both outputs are **committed**, and CI
regenerates and fails on any diff. `/help` at run time is used only to detect what a connected
instance supports — never to build the tool surface.

**Consequence worth keeping:** STMP's route set is pinned by `HelpContractTest`, so **adding an STMP
route breaks that test until `CONTRACT_VERSION` and `PINNED_ROUTES` move** — and then `contract.json`
here must be regenerated, or the plugin silently advertises a route set that no longer matches.
That chain has fired twice already (contract 8 → 9 when `/jwt/{name}/upload` landed).

## 5. Version floor

`contract_version` in `contract.json` is the floor the plugin was generated against.

- instance **below** it → refuse with an actionable message naming the required app version.
- instance **above** it → proceed with a warning; a newer contract may add routes.
- The version check costs **no approval tap** — `/help` is under a `DONT_DISTURB` default rule.

`plugin.yaml` has no field for another app's version (`requires_hermes` means Hermes,
`requires_plugins` means other Hermes plugins), so the floor exists only in this code and in the
README.

## 6. Every failure names its next step

| Bridge answer | What the tool returns |
|---|---|
| `403 caller_unverified` | "This caller is not approved on the device — approve it there, then retry." |
| `403 caller_denied` | "This caller is blocked on the device." — never retried |
| `403 denied` + `DENIED_UNATTENDED` | "Nobody approved it — the phone was locked or nobody was present." |
| `408` | "Approval window expired." — no automatic retry |
| `401 auth_expired` / `auth_required` | "Sign in again on the phone." |
| connection refused / timeout | "Device unreachable at `<base_url>`." |
| unknown secret name | returns the names that instance actually serves |
| unknown route | returns the routes that instance has |

Every call's timeout is longer than the approval window (60s + margin) so cron and gateway runs fail
cleanly instead of hanging.

## 7. The snapshot, and why it is not self-updating

- Bundled static skill ships; it says the device snapshot is authoritative.
- On the first successful `/help`, a capabilities snapshot is written into `plugin_data_dir()`.
- Regenerated **only when `contractVersion` changes** — one write per device, no churn.
- **Never written into the installed plugin tree.** That would be self-updating code, which the
  catalog rules forbid; the data dir is the honest home for per-device facts.

## 8. Traps that cost real time

- **Repo-scoped SSH, not the account key.** `origin` is
  `git@github.com-hermes-stmp:a7madgamal/hermes-stmp.git` — an alias with its own deploy key. An
  earlier attempt failed because the alias was written `github.com-hermes` (missing `-stmp`). The
  key exists on the gateway; pushing needs that alias, not `gh`.
- **The working clone is `/home/openclaw/src/hermes-stmp`, not a throwaway `/tmp` clone.** Editing
  the wrong copy produced a "push" of work nobody had.
- **`tools/catalog-pin.sh` checks what a human gets wrong.** It refuses to pin a commit that is not
  on the remote, and a `version` label that disagrees with `plugin.yaml` — the two ways a catalog
  PR can be wrong. The `hermes-agent` checkout lives at `~/code/hermes-agent`: full worktree, history
  cut to the last 50 commits (the real history is 1.2 GB of 72,982 commits an entry bump never reads).
- **Python here is 3.14 and disk has been tight.** `doctor`/`validate` were never run on this box
  because Hermes was not installed here — treat them as unverified until run somewhere Hermes lives.
- **A private detail leaked into the repo once** (a name and profanity in skill text of a public
  repo). It was caught in review before the pin. The §1 rule is the fix, and it applies to skills
  and tests, not just to README and manifest.

## 9. Release loop

```
# in /home/openclaw/src/hermes-stmp
tools/sync_contract.py            # after an STMP contract change
tools/generate.py                 # regenerate dispatch.py
# bump version in plugin.yaml
git commit && git push origin main          (via the -hermes-stmp alias)
tools/catalog-pin.sh              # writes the two-line bump branch in ~/code/hermes-agent
```
Then one PR against `NousResearch/hermes-agent`: `sha` → the new commit, `version` → the plugin's
version. Nothing else in the entry changes.

`provides_tools` only moves when STMP gains a whole new **capability class** — a new route inside
an existing plugin changes nothing in the manifest.

## 10. Open items at close

- **The AMO/source-attach work is STMP-side, not here.** The plugin's `stmp_oauth` surface is not
  part of the 13 tools; `POST /jwt/{name}/upload` and the verb whitelist are STMP.AI commits.
  If the plugin should expose uploads, that is a new tool = a capability class = a manifest change
  and a minor bump, not an edit.
- `doctor` / `validate` still unrun against a real Hermes install (see §8).
- `contract.json` trails STMP at contract 4 → STMP is at 9. Regenerating is the first task if the
  plugin is ever released again; until then the floor correctly refuses newer instances only if
  they *claim* less, and warns above.
