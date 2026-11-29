# Credential screens: one list, one way to add

## What is wrong, in the user's words

> *"this is fucking stupid. I expected add to just add not show yet another list. remove the
> duplicate list and move its functionality into the main list shown in the screen."*
>
> *"some show list on main screen and some don't — it's complete crap."*

(This topic only — Mido, 2026-11-29.)

Two defects, and they are different:

1. **A stale duplicate.** On the JWT screen, `0.55.1` added the Upload-folder section while the
   OAuth-style **credential list** stayed beside it: the screen now shows *two* lists of the same
   kind. The described field I just added went into the second one, which is why "add" felt like it
   opened a list rather than adding a row.
2. **No shared shape.** `SshActivity`, `JwtActivity`, `OauthActivity` and `SecretsActivity` were
   each written separately, and they drifted: some put the list on the main screen, some behind a
   tap; some lead with ADD, some with ADD + ADD FROM TEMPLATE; one puts delete on its own row and
   another puts it next to destructive neighbours. Nothing enforces sameness, so every new screen
   is a fresh coin toss.

## The rule this plan adopts

**One screen = one list of the things it owns, and every mutation happens on the row it affects.**

- The list lives on the screen. Never behind a tap, never duplicated in a second section.
- **Add is one control at the top of the list**, and it inserts a row in place — it does not open a
  second list, a chooser, or a "manage" screen.
- **Row actions are on the row**, in a fixed order, with the destructive one separated.
- **A screen that has no rows says so in the list area**, with the action that fills it — not in a
  separate empty state the user has to dismiss.

## Per-screen decisions

| Screen | Today | After |
|---|---|---|
| `SshActivity` | one list, ADD at bottom, per-row `copy public key` / `describe` / `delete` | list unchanged, **ADD moves to the list header**, row actions in the fixed order |
| `JwtActivity` | credentials list **plus** an Upload-folder section | **one list**; the folder grant becomes a single header control ("Upload folder · granted STMP ✓") that opens its own sheet rather than occupying a second list block |
| `OauthActivity` | same shape as JWT, plus import-from-JSON | same as JWT; import moves into the header controls beside ADD |
| `SecretsActivity` | list, ADD SECRET + ADD FROM TEMPLATE as two block buttons, delete on its own row | **one ADD control** that opens a sheet offering "blank" or "from template" as the first choice inside it; delete stays separated |

**Why the folder grant becomes a header control.** It is not a collection — there is exactly one
folder, or none. A section header plus a paragraph plus a button for a single boolean is what makes
the screen look like a list of two things. One row in the header row says it in a line.

**Why ADD absorbs "from template".** Two big buttons both starting with "ADD" is a choice the user
did not ask to make at that moment; the template is a faster blank form, not a different kind of
thing. The sheet's first question is "blank or template?" and the rest of the flow is identical.

## What is deliberately NOT unified

- **Per-screen row content stays screen-specific.** An SSH row shows a pin state; a secret row shows
  nothing but its name. Forcing one row template would either add noise or hide a fact.
- **Add dialogs stay separate.** They ask for different fields; a shared dialog would be a form with
  half its inputs invisible. What is shared is the PLACEMENT and the BEHAVIOUR, not the form.

## Enforcement, so it cannot drift again

1. **A `CredentialScreenShapeTest`** — a source scan, the same technique `HelpContractTest` uses for
   the route pin, asserting that each of the four activities:
   - has exactly one `listContainer`,
   - adds it to the content exactly once,
   - calls no `Theme.sectionHeader` for a section that contains a second list container.
2. Pinned row-action ORDER per screen, in the same test, so a new action cannot be dropped between
   `reveal` and `delete`.
3. A line in `docs/plans/README.md` pointing here, and a paragraph in the app's `AGENTS`-equivalent
   note: *a screen owns one list; mutations happen on the row.*

## Order of work

1. Write the shape test. It fails on today's `JwtActivity` (two list-shaped sections) — that is the
   evidence.
2. JWT: fold the folder grant into the header, remove the duplicate section, keep one list.
3. OAuth: same, and move import into the header controls.
4. Secrets: one ADD that offers blank/template inside the sheet.
5. SSH: move ADD to the header, fix action order.
6. Build, hand over, and walk the three screens on the phone.

## Open question

**Should the ADD control sit in the list header row (next to the section title) or as a full-width
button directly under it?** A header-row `+` is quieter and matches the app's paper aesthetic; a
full-width button is easier to hit and reads as the primary action. I lean to the header-row `+`
with the sheet carrying the verb ("Add SSH connection"), because a full-width green button per
section is what made the page look like a stack of lists. Your call.
