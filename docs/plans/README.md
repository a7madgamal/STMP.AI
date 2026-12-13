# Design plans

Historical design documents. They record **decisions and their reasoning at the time**, not the
current state of the code. Where a plan disagrees with the source, the source wins.

They are kept because the "why" behind a rule is usually invisible in the code — a comment can say
"validate before the gate", but only the plan says which outage made that necessary.

| Document | What it covers |
|---|---|
| [LOGGING-AND-POLICY-PLAN.md](LOGGING-AND-POLICY-PLAN.md) | The approval gate, the policy model, and the audit log. The largest one, and the one most rules trace back to. |
| [SECRET-BROKER-PLAN.md](SECRET-BROKER-PLAN.md) | Third-party API calls routed through the phone, so keys never leave it. |
| [EXCEPTIONS-PLAN.md](EXCEPTIONS-PLAN.md) | Per-`plugin × verb` rules on the exceptions screen. |
| [GOOGLE-GATEWAY-PLAN.md](GOOGLE-GATEWAY-PLAN.md) | Planned: Gmail/Calendar/Drive as first-class capabilities. |
| [PROTON-PLAN.md](PROTON-PLAN.md) | Whether Proton exposes anything usable at all. |
| [TASKER-PLAN.md](TASKER-PLAN.md) | Notification-driven automation. |
| [SECURITY-REVIEW.md](SECURITY-REVIEW.md) | The threat model and what it deliberately does not defend against. |
| [SHELL-HIGHLIGHT-PLAN.md](SHELL-HIGHLIGHT-PLAN.md) | The zsh-compatible shell lexer, and what the SSH card does with it. |
| [REFINED-PAPER-CLEANUP-PLAN.md](REFINED-PAPER-CLEANUP-PLAN.md) | The locked Direction A UI/UX cleanup: paper visual system, three-tab structure, approval hierarchy and motion. |
| [APPROVAL-TIP-PLAN.md](APPROVAL-TIP-PLAN.md) | The resting approval tip: a paper wedge instead of a full-screen modal, the strip window, and the one-Activity handover that lets the stack promote. |
| [DENY-REASON-PLAN.md](DENY-REASON-PLAN.md) | The long-press reason sheet on DENY: why the reason travels to the caller, the one-off 30s extension, and why the bar jumps. |
| [FILES-PLUGIN-PLAN.md](FILES-PLUGIN-PLAN.md) | The `files` plugin: SAF folder grant, READ and WRITE only (no delete, ever), 200 MiB streamed with a progress notice, refuse on collision. |
| [FOREGROUND-ONLY-BRIDGE-PLAN.md](FOREGROUND-ONLY-BRIDGE-PLAN.md) | The bridge only answers while the app is foregrounded (Honor, not Samsung): service-killed vs process-frozen, one measurement to tell them apart, and the wake lock / battery exemption / OEM guidance that defend against both. |
| [CREDENTIAL-SCREENS-PLAN.md](CREDENTIAL-SCREENS-PLAN.md) | One list per screen, ADD inserts in place, row actions on the row: the SSH/JWT/OAuth/Secrets screens had drifted into two lists and three add-flows. Includes the source-scan test that stops it drifting again. |
| [SSH-DESCRIPTION-PLAN.md](SSH-DESCRIPTION-PLAN.md) | An optional `description` on each SSH connection — what the machine is and when to use it — exposed on cards, `/help`, `/debug` and the SSH screen, with contractVersion 10. |
| [UNATTENDED-AND-LIVENESS-PLAN.md](UNATTENDED-AND-LIVENESS-PLAN.md) | Two defects from one symptom: no visible path for an unattended request that needs an unlock (a doorbell), and a green status that never proved a real connect. Tests first in both. |
| [HERMES-STMP-KNOWLEDGE.md](HERMES-STMP-KNOWLEDGE.md) | What the Hermes plugin (`a7madgamal/hermes-stmp`) needs from STMP and why: the contract generated from `HelpContractTest`, the version floor, the failure table, and the release loop. Written when that topic closed. |
| [SSH-ADD-ROUTE-PLAN.md](SSH-ADD-ROUTE-PLAN.md) | `POST /ssh/add`: the same offer-a-form shape as the secrets route, plus the two things Mido named — it can never be added automatically, and it demands a fingerprint whatever the gate preference says (`Route.requiresBiometric`, an absolute floor that also removes the exception tap). |
| [SECRET-ADD-ROUTE-PLAN.md](SECRET-ADD-ROUTE-PLAN.md) | `POST /secrets/add`: a route that raises a prefilled add form and refuses to write. The value field is unrepresentable in the request, the human's SAVE is the only write, and a source-scan test fails the build if a write is ever added to the route. |
| [UPLOAD-ROUTES-PLAN.md](UPLOAD-ROUTES-PLAN.md) | The upload approval card (one card per route, not per plugin), the multipart part-name whitelist, and the planned `/jwt/{name}/upload` that keeps a credential tied to its own allowlist. |

## Reading order

Start with `SECURITY-REVIEW.md` — it states the threat model the rest assume. Then
`LOGGING-AND-POLICY-PLAN.md`, because almost every other rule is a consequence of it.

## These are not documentation

For how to run or configure the bridge, see [../README.md](../../README.md). For what changed and
when, see [../../CHANGELOG.md](../../CHANGELOG.md).
