package com.mido.phonebridge

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.mido.phonebridge.core.PluginError
import com.mido.phonebridge.core.SecretTemplate
import com.mido.phonebridge.core.SecretTemplates
import com.mido.phonebridge.core.SecretVault
import com.mido.phonebridge.ui.PaperDialog
import com.mido.phonebridge.ui.Theme
import com.mido.phonebridge.ui.showDestructive
import com.mido.phonebridge.ui.showSecure

/**
 * The secret CRUD screen (plan D1/D7, plus the hardening list).
 *
 * Hardening that is not optional here:
 *  - `FLAG_SECURE`: no screenshots, and the value never appears in the recents
 *    thumbnail. This is the one screen where a screenshot is a credential leak.
 *  - names are listed, values are NOT: revealing a value is its own explicit tap.
 *  - the value field is password-style with autofill off, so neither the keyboard
 *    nor an autofill service learns it.
 *  - nothing here is logged. A throw in this path must not carry the value.
 *
 * The screen assumes the vault is unlocked (the app lock on load did that). If it is
 * not, it says so rather than pretending — `secret_locked` is a real state.
 */
class SecretsActivity : Activity() {

    /**
     * The route's handover: `POST /secrets/add` answers "open the form", and this Activity is where
     * the form lives. The action and extras are the contract between that route and this screen.
     *
     * **None of these extras is a credential.** There is no value extra, and there never will be:
     * `SecretAddRequest` cannot carry one, and the dialog leaves the value field empty for the
     * human. Adding a value extra here would be the whole security property of the route undone in
     * one line, so `SecretAddRouteSourceTest` also scans this file for a value extra.
     */
    companion object {
        const val ACTION_ADD_PREFILLED = "com.mido.phonebridge.action.ADD_PREFILLED"
        const val EXTRA_NAME = "prefill_name"
        const val EXTRA_DOCS = "prefill_docs"
        const val EXTRA_KEY_LINK = "prefill_key"
        const val EXTRA_HOSTS = "prefill_hosts"
        const val EXTRA_WIDENS = "prefill_widens"
        const val EXTRA_CALLER = "prefill_caller"
    }

    private lateinit var listContainer: LinearLayout
    private lateinit var header: TextView

    /** Set while a prefill is in flight, so `onResume`'s repaint cannot race the dialog. */
    private var prefillConsumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No screenshots, no recents thumbnail of a secret.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )

        val pad = Theme.dp(this, Theme.SCREEN_GUTTER_DP)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = Theme.sheet(Theme.BG)
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)

        header = TextView(this).apply {
            textSize = Theme.TEXT_DETAIL_SP
            setTextColor(Theme.ON_SURFACE_VARIANT)
        }
        content.addView(header)

        // **ONE list, one `+`.** ADD SECRET and ADD FROM TEMPLATE were two full-width buttons, so
        // the screen offered a choice before the user knew what the choice was. A template is a
        // faster blank form, not a different kind of thing — so it is the FIRST question inside the
        // sheet the `+` opens, and the page has one list and one way in (Mido, 2026-11-29).
        content.addView(
            Theme.sectionHeaderWithAction(this, "Secrets", "+ Add") { addRow() }
        )

        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(listContainer)

        root.addView(scroll)
        setContentView(Theme.inset(root))
        render()
        consumePrefill(intent)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    /**
     * A second request while this screen is already open. `SINGLE_TOP` means `onNewIntent`, not a
     * second Activity — without this the form would simply never appear the second time, which is
     * the dead-tap class of bug this release is removing.
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumePrefill(intent)
    }

    /**
     * Open the ordinary add dialog, prefilled with what the route offered — and nothing else.
     *
     * **Why the prefill is consumed here rather than passed straight to the dialog.** A rotation or
     * a re-launch replays the Intent, and a dialog that reopens itself after the human already
     * cancelled it is a dialog they cannot get rid of. The extras are stripped once, so a replayed
     * Intent finds nothing to do.
     *
     * A locked vault is answered with the screen's own honest line rather than a dialog that could
     * not save — the route already refused the dead states, but the vault can lock between the
     * approval and the tap.
     */
    private fun consumePrefill(source: Intent?) {
        if (prefillConsumed) return
        if (source?.action != ACTION_ADD_PREFILLED) return
        prefillConsumed = true

        val name = source.getStringExtra(EXTRA_NAME)?.trim().orEmpty()
        val docs = source.getStringExtra(EXTRA_DOCS).orEmpty()
        val keyLink = source.getStringExtra(EXTRA_KEY_LINK).orEmpty()
        val hosts = source.getStringExtra(EXTRA_HOSTS).orEmpty()
        val widens = source.getBooleanExtra(EXTRA_WIDENS, false)

        // Do not let a replay re-open the form.
        source.action = null
        source.removeExtra(EXTRA_NAME)
        source.removeExtra(EXTRA_DOCS)
        source.removeExtra(EXTRA_KEY_LINK)
        source.removeExtra(EXTRA_HOSTS)
        source.removeExtra(EXTRA_WIDENS)

        if (name.isEmpty()) {
            Debug.log("secrets/add prefill ignored: no name")
            return
        }
        if (!SecretVault.isUnlocked()) {
            // The route checked the DEAD states; this is the ordinary locked case, and the only
            // honest answer is to say so. Opening the form would build a save button that fails.
            toast("vault locked — unlock the app, then tap + Add")
            Debug.log("secrets/add prefill refused: vault locked")
            return
        }
        addSecretDialog(
            existing = null,
            template = null,
            // A distinct shape so the dialog can say WHERE this came from. Without it the human
            // sees a form that appeared on its own and cannot tell it apart from their own tap.
            offeredBy = source.getStringExtra(EXTRA_CALLER),
            prefill = Prefill(name, docs, keyLink, hosts, widens),
        )
    }

    /**
     * The one way in: blank, or from a template.
     *
     * **The choice moved INSIDE the flow.** Two block buttons ("ADD SECRET" / "ADD FROM TEMPLATE")
     * asked the user to pick a path before knowing what either looked like, and made the page read
     * as a stack of actions. Here the first question is the only one that differs between the two
     * paths, and manual entry stays exactly as it was — most secrets are not on any list.
     */
    private fun addChoiceSheet() {
        PaperDialog.show(
            ctx = this,
            title = "Add secret",
            body = Theme.text(
                this,
                "A template pre-fills the name, docs link and allowed hosts for a known service. " +
                    "A blank secret asks for those yourself, which is the only option for a service " +
                    "that has no template.",
                Theme.TEXT_DETAIL_SP, Theme.ON_SURFACE_VARIANT,
            ),
            actions = listOf(
                "from template" to { pickTemplate() },
                "blank" to { addSecretDialog() },
            ),
            style = { index ->
                if (index == 0) Theme.ButtonStyle.PRIMARY else Theme.ButtonStyle.NEUTRAL
            },
        )
    }

    /**
     * The single way to add: the list's own `+`. Named so the shape test can assert every
     * credential screen has exactly one entry point for adding.
     */
    private fun addRow() = addChoiceSheet()

    private fun render() {
        val unlocked = SecretVault.isUnlocked()
        header.text = if (unlocked) {
            "Vault unlocked for this session. Values are revealed one at a time."
        } else {
            "Vault locked — reopen the app and scan your fingerprint."
        }

        listContainer.removeAllViews()
        // **This screen lists ONLY entries with no owner.**
        //
        // It used to filter `startsWith("ssh-") || startsWith("jwt-")`, which made one screen
        // know two other plugins' naming conventions — and every new credential plugin had to come
        // back and edit this line. Ownership is now declared by whichever plugin writes the entry
        // (`SecretVault.put(owner = …)`) and read here as a fact, so this screen contains no plugin
        // id, no prefix and no Kind check. Adding `oauth` or anything after it changes nothing here.
        //
        // Mido, 2026-11-19: *"each plugin should handle its own secrets"*.
        val names = try {
            SecretVault.unowned(this)
        } catch (e: Exception) {
            listContainer.addView(row("vault unreadable", e.message ?: "", Theme.DANGER_SURFACE))
            emptyList()
        }
        if (names.isEmpty()) {
            listContainer.addView(
                row(
                    "no secrets yet",
                    "tap ADD SECRET.",
                    Theme.SURFACE
                )
            )
        }
        for (n in names) {
            val rowView = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Theme.dp(this@SecretsActivity, 14), Theme.dp(this@SecretsActivity, 12),
                    Theme.dp(this@SecretsActivity, 14), Theme.dp(this@SecretsActivity, 12))
                background = Theme.outlined(this@SecretsActivity, Theme.SURFACE, Theme.RADIUS_CARD)
            }
            rowView.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = Theme.dp(this@SecretsActivity, 10) }

            // **No Kind guard is needed any more, and its absence is the point.** The only entries
            // that reach this loop are unowned ones, and an unowned entry is by definition a plain
            // API credential. A signing key or a private key cannot appear here, because whoever
            // wrote it declared an owner — so there is no branch to keep in sync and nothing to
            // forget when a new credential plugin ships.

            rowView.addView(Theme.text(this, n, 16f))
            val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            buttons.addView(small("reveal") { revealValue(n) })
            buttons.addView(small("replace") { addSecretDialog(n) })
            rowView.addView(buttons)

            // **Delete is on its own line, away from the keys that only read or change a
            // value.** Reveal and Replace both open something you can back out of; Delete
            // destroys the vault entry, and for an API key that means re-issuing it at the
            // provider. On one row the three sit ~8dp apart at the same size and shape, so a
            // mis-tap one key over is unrecoverable.
            //
            // The dialog already has this care — `confirmDelete` uses `.showDestructive()`, and
            // its comment says the destroying control must not be where a stray confirm lands.
            // That reasoning stops at the dialog; this is the same reasoning applied to the
            // card the dialog is opened from.
            val destructive = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            destructive.addView(
                Theme.button(this, "delete", Theme.ButtonStyle.GHOST, small = true) { confirmDelete(n) }
            )
            rowView.addView(
                destructive,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = Theme.dp(this@SecretsActivity, 4) },
            )
            // The two links (plan: docs + key issuance). Plaintext, so they are readable
            // while the vault is shut — which is when you actually want them, right after
            // a call failed. Shown as their own row, above the actions, because "where do
            // I fix this key" is the question the row exists to answer.
            val links = try {
                SecretVault.meta(this, n)
            } catch (e: Exception) {
                SecretVault.SecretMeta()
            }
            // --- links, one URL per line ---
            //
            // These used to be two chips reading "docs ↗" and "key ↗": the URL itself was never
            // on screen, so you could not tell WHICH page a chip would open, and could not copy
            // one. Mido, 2026-11-04: *"secrets need each url in a line, and they need to be
            // clickable links"*.
            //
            // A full URL is long and has no spaces, so it needs `breakStrategy` set explicitly:
            // without it the default hyphenation splits `https://api.example.com/v1/keys` at an
            // arbitrary character and the link becomes uncopyable.
            if (links.docs.isNotEmpty()) rowView.addView(linkLine(links.docs) { openLink(n, "API docs", links.docs) })
            if (links.key.isNotEmpty()) rowView.addView(linkLine(links.key) { openLink(n, "key page", links.key) })

            val linkRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            if (links.docs.isEmpty()) linkRow.addView(small("+ docs") { openLink(n, "API docs", links.docs) })
            if (links.key.isEmpty()) linkRow.addView(small("+ key link") { openLink(n, "key page", links.key) })
            linkRow.addView(small("edit links") { editLinksDialog(n, links) })
            rowView.addView(linkRow)

            // Allowed hosts, PER SECRET. This is the security boundary: a secret may
            // only reach its own hosts. Shown per secret (not once globally) because
            // that is now the truth — the todoist key cannot be sent to a host that
            // some other secret happens to have approved.
            rowView.addView(Theme.text(
                this,
                if (links.hosts.isEmpty()) "no hosts allowed — every call will be refused"
                else "allowed: ${links.hosts.joinToString(", ")}",
                13f,
                if (links.hosts.isEmpty()) Theme.WARNING else Theme.ON_SURFACE_VARIANT
            ).apply { setPadding(0, Theme.dp(this@SecretsActivity, 6), 0, 0) })

            val hostRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            hostRow.addView(small("+ host") { addHostDialog(n) })
            for (h in links.hosts) {
                hostRow.addView(small("✕ $h") {
                    try {
                        SecretVault.revokeHost(this, n, h)
                    } catch (e: PluginError) {
                        toast("${e.code}: ${e.message}")
                    }
                    render()
                })
            }
            rowView.addView(hostRow)
            listContainer.addView(rowView)
        }
    }

    private fun row(title: String, detail: String, color: Int) = TextView(this).apply {
        text = "$title\n$detail"
        textSize = Theme.TEXT_BODY_SP
        setTextColor(Theme.ON_SURFACE)
        com.mido.phonebridge.ui.Theme.padCard(this@SecretsActivity, this)
        background = com.mido.phonebridge.ui.Theme.card(this@SecretsActivity, color)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = Theme.dp(this@SecretsActivity, 6) }
    }

    /**
     * One URL, on its own line, and tappable.
     *
     * Underlined and in the accent colour so it reads as a link rather than as a value, because
     * this app prints plenty of plain monospace values (fingerprints, keys) that are NOT links.
     * A row that looks identical to those but opens a browser on tap is a trap.
     */
    private fun linkLine(url: String, onClick: () -> Unit): android.widget.TextView =
        TextView(this).apply {
            text = url
            textSize = Theme.TEXT_DETAIL_SP
            setTextColor(Theme.ACCENT)
            paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
            // A long URL must WRAP, not be split mid-token by hyphenation: a broken URL cannot be
            // copied, which defeats the point of showing it.
            breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE
            setPadding(0, Theme.dp(this@SecretsActivity, 6), 0, 0)
            isClickable = true
            isFocusable = true
            isSingleLine = false
            setOnClickListener { onClick() }
        }

    private fun small(label: String, onClick: () -> Unit): MaterialButton =
        Theme.button(this, label, Theme.ButtonStyle.NEUTRAL, small = true, onClick = onClick).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = Theme.dp(this@SecretsActivity, 6) }
        }

    // --- actions ---

    /**
     * Reveal one value. Requires an unlocked vault; the reveal is its own explicit tap,
     * and the value is shown in a dialog the user dismisses — never listed in the rows.
     */
    private fun revealValue(name: String) {
        val value = try {
            SecretVault.get(this, name)
        } catch (e: PluginError) {
            toast("cannot reveal: ${e.code}")
            return
        }
        AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage(value)
            .setPositiveButton("hide", null)
            .showSecure()
    }

    /**
     * Open a stored link. Refuses an empty link with a plain message rather than
     * silently doing nothing, and never opens anything that is not https — the vault
     * already enforces that on write, this is the second gate.
     */
    private fun openLink(secret: String, what: String, url: String) {
        if (url.isEmpty()) {
            toast("no $what set for '$secret' — tap edit links")
            return
        }
        if (!url.startsWith("https://")) {
            toast("refusing to open a non-https link")
            return
        }
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun editLinksDialog(name: String, current: SecretVault.SecretMeta) {
        val docsField = EditText(this).apply {
                // Explicit colours: the platform default is white-on-cream here.
                setTextColor(Theme.ON_SURFACE)
                setHintTextColor(Theme.ON_SURFACE_VARIANT)
                highlightColor = Theme.ACCENT
            hint = "API docs (https://…)"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(current.docs)
        }
        val keyField = EditText(this).apply {
                // Explicit colours: the platform default is white-on-cream here.
                setTextColor(Theme.ON_SURFACE)
                setHintTextColor(Theme.ON_SURFACE_VARIANT)
                highlightColor = Theme.ACCENT
            hint = "where to get the key (https://…)"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(current.key)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Theme.dp(this@SecretsActivity, 16), Theme.dp(this@SecretsActivity, 8),
                Theme.dp(this@SecretsActivity, 16), 0)
            addView(docsField)
            addView(keyField)
        }
        AlertDialog.Builder(this)
            .setTitle("Links for '$name'")
            .setView(box)
            .setPositiveButton("save") { _, _ ->
                try {
                    SecretVault.setLinks(
                        this, name,
                        docsField.text.toString().trim(),
                        keyField.text.toString().trim()
                    )
                    render()
                } catch (e: PluginError) {
                    toast("${e.code}: ${e.message}")
                }
            }
            .setNegativeButton("cancel", null)
            .showSecure()
    }

    /**
     * Pick a template, then open the normal add dialog prefilled from it.
     *
     * Deliberately a thin chooser rather than a separate form: the save path, the validation and
     * the vault write are all the SAME code as manual entry. A template is just five prefilled
     * strings, so there is no second way for a secret to be created and therefore no second set
     * of bugs.
     */
    private fun pickTemplate() {
        if (!SecretVault.isUnlocked()) {
            toast("vault locked — unlock the app first")
            return
        }
        // A template for a name that already exists would open a "Replace" flow without saying
        // so, and could wipe a host list the human had narrowed. Say it in the picker instead.
        val existing = try {
            SecretVault.names(this).toSet()
        } catch (e: Exception) {
            emptySet()
        }
        val labels = SecretTemplates.ALL.map { t ->
            if (t.name in existing) "${t.displayName} — already added" else "${t.displayName} — ${t.note}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Add from template")
            .setItems(labels) { _, which ->
                val t = SecretTemplates.ALL[which]
                if (t.name in existing) {
                    toast("'${t.name}' already exists — use replace on its row")
                } else {
                    addSecretDialog(template = t)
                }
            }
            .setNegativeButton("cancel", null)
            .showSecure()
    }

    /**
     * What a route offered. Every field is non-secret by construction — there is no value here,
     * and that absence is the point.
     */
    private class Prefill(
        val name: String,
        val docs: String,
        val key: String,
        val hosts: String,
        val widens: Boolean,
    )

    private fun addSecretDialog(
        existing: String? = null,
        template: SecretTemplate? = null,
        /**
         * The caller that offered this form, when it came from `POST /secrets/add`. Null for every
         * form the human opened themselves.
         */
        offeredBy: String? = null,
        prefill: Prefill? = null,
    ) {
        if (!SecretVault.isUnlocked()) {
            toast("vault locked — unlock the app first")
            return
        }
        var existingLinks = when {
            // A template supplies the meta for a NEW secret. Editing an existing one always reads
            // what is stored — a template must never overwrite a host list someone already
            // narrowed, because that list is the security boundary.
            template != null && existing == null ->
                SecretVault.SecretMeta(template.docs, template.key, template.hosts)
            existing != null -> try {
                SecretVault.meta(this, existing)
            } catch (e: Exception) {
                SecretVault.SecretMeta()
            }
            else -> SecretVault.SecretMeta()
        }
        // A route's offer wins over the empty defaults, and never over stored metadata: a
        // `prefill` only exists for a NEW name, which `SecretAdd.decide` has already checked.
        if (prefill != null) {
            existingLinks = SecretVault.SecretMeta(
                prefill.docs,
                prefill.key,
                // The route's hosts arrive as the dialog field's own comma-separated shape, so the
                // split rule is the one this screen already uses for saving.
                parseHosts(prefill.hosts),
            )
        }
        val nameField = EditText(this).apply {
                // Explicit colours: the platform default is white-on-cream here.
                setTextColor(Theme.ON_SURFACE)
                setHintTextColor(Theme.ON_SURFACE_VARIANT)
                highlightColor = Theme.ACCENT
            hint = "name (lowercase, e.g. todoist)"
            inputType = InputType.TYPE_CLASS_TEXT
            // Editable when CONFIRMING a name, or when a ROUTE offered this form.
            //
            // A template's name is fixed: it is the plugin id, and the template's docs/hosts were
            // chosen for that one service, so renaming it to "notion" would attach Todoist's hosts
            // to a secret called notion and quietly mislabel the whole entry.
            //
            // **A route's name must be shown AND editable.** It was disabled, which meant the
            // offered name arrived as a silent default the human could neither confirm nor correct
            // — the opposite of "never automatically or silently change config". Mido, 2026-12-09:
            // *"a name wasn't suggested. make it required"*. It is prefilled and focused now, so the
            // human sees exactly what will be saved before they save it.
            isEnabled = existing == null && template == null
            setText(existing ?: template?.name ?: prefill?.name ?: "")
        }
        val valueField = EditText(this).apply {
                // Explicit colours: the platform default is white-on-cream here.
                setTextColor(Theme.ON_SURFACE)
                setHintTextColor(Theme.ON_SURFACE_VARIANT)
                highlightColor = Theme.ACCENT
            hint = "secret value"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            // The keyboard and any autofill service must never learn this.
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        }
        // The two links are NOT secret (they are pointers, not credentials), so they are
        // ordinary text fields and they are stored in the plaintext index. Both optional:
        // a secret with no links is legal, it just cannot point you anywhere.
        val docsField = EditText(this).apply {
                // Explicit colours: the platform default is white-on-cream here.
                setTextColor(Theme.ON_SURFACE)
                setHintTextColor(Theme.ON_SURFACE_VARIANT)
                highlightColor = Theme.ACCENT
            hint = "API docs URL (optional)"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(existingLinks.docs)
        }
        val keyField = EditText(this).apply {
                // Explicit colours: the platform default is white-on-cream here.
                setTextColor(Theme.ON_SURFACE)
                setHintTextColor(Theme.ON_SURFACE_VARIANT)
                highlightColor = Theme.ACCENT
            hint = "where to get the key (optional)"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(existingLinks.key)
        }
        // Allowed hosts live in the SAME dialog as everything else about the secret:
        // a secret and its domains are one thing, so creating one is one form, not a
        // form plus a second trip to a host list. Comma-separated, prefilled from what
        // is already stored so a replace does not silently drop the rules.
        val hostsField = EditText(this).apply {
                // Explicit colours: the platform default is white-on-cream here.
                setTextColor(Theme.ON_SURFACE)
                setHintTextColor(Theme.ON_SURFACE_VARIANT)
                highlightColor = Theme.ACCENT
            hint = "allowed hosts (comma-separated, e.g. api.todoist.com)"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(existingLinks.hosts.joinToString(", "))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Theme.dp(this@SecretsActivity, 16), Theme.dp(this@SecretsActivity, 8),
                Theme.dp(this@SecretsActivity, 16), 0)
            addView(nameField)
            addView(valueField)
            addView(docsField)
            addView(keyField)
            addView(hostsField)
        }
        // A needed-but-empty field must be the one the keyboard is pointed at, or "required" is a
        // rule the human discovers by failing. The value field is still empty and untouched.
        if (prefill != null) nameField.requestFocus()
        // **The form says where it came from.** A prefilled dialog that appears without a source
        // line is indistinguishable from the human's own `+`, and the one thing they need to know
        // here is that a CALLER filled it in — and, when true, that it puts a credential on hosts
        // they did not choose.
        if (prefill != null) {
            box.addView(
                Theme.text(
                    this,
                    (offeredBy?.let { "offered by $it" } ?: "offered by a caller") +
                        if (prefill.widens) {
                            "\n" + com.mido.phonebridge.core.SecretAdd.wideningSentence(prefill.name)
                        } else "",
                    Theme.TEXT_DETAIL_SP,
                    if (prefill.widens) Theme.WARNING else Theme.ON_SURFACE_VARIANT,
                )
            )
        }
        AlertDialog.Builder(this)
            .setTitle(
                when {
                    existing != null -> "Replace '$existing'"
                    template != null -> "Add ${template.displayName}"
                    prefill != null -> "Add ${prefill.name}"
                    else -> "Add secret"
                }
            )
            .setView(box)
            .setPositiveButton("save") { _, _ ->
                val n = (existing ?: template?.name ?: nameField.text.toString()).trim()
                if (n.isEmpty()) {
                    // The dialog does not dismiss on an empty name: a closed dialog plus a toast is
                    // how a form "just disappears" and the typed value is lost.
                    toast("give it a name first — the name is the plugin id")
                    return@setPositiveButton
                }
                val v = valueField.text.toString()
                try {
                    SecretVault.put(
                        this, n, v,
                        docsField.text.toString().trim(),
                        keyField.text.toString().trim(),
                        parseHosts(hostsField.text.toString())
                    )
                    // Registering the plugin makes it routable without a restart.
                    BridgeService.registerSecretPlugin(applicationContext, n)
                    toast("saved '$n'")
                    render()
                } catch (e: PluginError) {
                    toast("${e.code}: ${e.message}")
                }
            }
            .setNegativeButton("cancel", null)
            .showSecure()
    }

    /**
     * Split the hosts field into rules. Commas and whitespace both separate, because
     * people type both; empties are dropped so a trailing comma is not an error. The
     * rules themselves are validated by the vault, which is the single authority.
     */
    private fun parseHosts(raw: String): List<String> =
        raw.split(',', ' ', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun confirmDelete(name: String) {
        AlertDialog.Builder(this)
            .setTitle("Delete '$name'?")
            .setMessage("The secret is removed from the vault and its ciphertext goes with the next write.")
            .setPositiveButton("delete") { _, _ ->
                try {
                    SecretVault.delete(this, name)
                    toast("deleted '$name'")
                    render()
                } catch (e: PluginError) {
                    toast("${e.code}: ${e.message}")
                }
            }
            .setNegativeButton("cancel", null)
            // keep-first: the platform focuses the POSITIVE button, so the one that destroys the
            // record must not be where a stray confirm lands.
            .showDestructive()
    }

    private fun addHostDialog(secret: String) {
        val field = EditText(this).apply {
                // Explicit colours: the platform default is white-on-cream here.
                setTextColor(Theme.ON_SURFACE)
                setHintTextColor(Theme.ON_SURFACE_VARIANT)
                highlightColor = Theme.ACCENT
            hint = "api.todoist.com or *.todoist.com"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val box = LinearLayout(this).apply {
            setPadding(Theme.dp(this@SecretsActivity, 16), Theme.dp(this@SecretsActivity, 8),
                Theme.dp(this@SecretsActivity, 16), 0)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Allow a host for '$secret'")
            .setView(box)
            .setPositiveButton("allow") { _, _ ->
                try {
                    SecretVault.allowHost(this, secret, field.text.toString())
                    render()
                } catch (e: PluginError) {
                    toast("${e.code}: ${e.message}")
                }
            }
            .setNegativeButton("cancel", null)
            .showSecure()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        // Deliberately never logs the value — only the outcome code.
        Debug.log("secrets screen: $msg")
    }
}
