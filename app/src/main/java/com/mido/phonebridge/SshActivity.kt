package com.mido.phonebridge

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.mido.phonebridge.core.PluginError
import com.mido.phonebridge.core.SecretVault
import com.mido.phonebridge.plugins.ssh.SshConnection
import com.mido.phonebridge.plugins.ssh.SshKeygen
import com.mido.phonebridge.ui.Theme
import com.mido.phonebridge.ui.showDestructive
import com.mido.phonebridge.ui.PaperDialog
import com.mido.phonebridge.ui.labelledField
import com.mido.phonebridge.ui.showSecure

/**
 * SSH connections: one row per host, with its public key ready to copy.
 *
 * **Its own screen, not a section of Secrets** (Mido, 2026-10-21: *"for ssh connection it's own
 * screen because I will have a couple"*). An SSH connection is not a name and a value — it is a
 * host, a port, a user, a generated key and a pinned fingerprint, and the operations you want to
 * perform against it are nothing like "send this API a request".
 *
 * **The private key is never rendered here either.** It goes straight from [SshKeygen] into the
 * vault at creation and is never read back for display; only the public half is shown. The Secrets
 * screen refuses to reveal `kind = SSH` entries for the same reason.
 */
class SshActivity : Activity() {

    /**
     * The route's handover: `POST /ssh/add` answers "open the form", and this is where the form
     * lives. Action and extras are the contract between the two.
     *
     * **There is no private-key extra and no fingerprint extra, and there will not be one.** The
     * route refuses both by name (`key_not_accepted`, `host_key_not_accepted`), and a prefill that
     * could carry either would undo the whole design in one line. `SshAddRouteSourceTest` also
     * scans this file for them.
     */
    companion object {
        const val ACTION_ADD_PREFILLED = "com.mido.phonebridge.action.SSH_ADD_PREFILLED"
        const val EXTRA_NAME = "prefill_name"
        const val EXTRA_HOST = "prefill_host"
        const val EXTRA_USER = "prefill_user"
        const val EXTRA_PORT = "prefill_port"
        const val EXTRA_DESCRIPTION = "prefill_description"
        const val EXTRA_CALLER = "prefill_caller"
    }

    private lateinit var listContainer: LinearLayout
    private lateinit var header: TextView

    /** Set while a prefill is in flight, so `onResume`'s repaint cannot race the sheet. */
    private var prefillConsumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A public key is not a secret, but the screen sits next to one and a screenshot of a
        // half-built connection dialog is not worth the risk.
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
            android.view.WindowManager.LayoutParams.FLAG_SECURE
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

        content.addView(
            Theme.sectionHeaderWithAction(this, "SSH connections", "+ Add") { addDialog() }
        )
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(listContainer)

        content.addView(
            Theme.text(
                this,
                "Each connection generates its own ed25519 key on this phone. Paste the public key " +
                    "into the server's ~/.ssh/authorized_keys once — the private half never leaves " +
                    "the vault.",
                12f, Theme.ON_SURFACE_VARIANT
            ).apply { setPadding(0, Theme.dp(this@SshActivity, 14), 0, 0) }
        )

        root.addView(scroll)
        setContentView(Theme.inset(root))
        render()
        consumePrefill(intent)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    /** `SINGLE_TOP`: a second offer while this screen is open arrives here, not as a new Activity. */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumePrefill(intent)
    }

    /**
     * Open the ordinary add sheet, prefilled with what the route offered.
     *
     * Consumed once and stripped, for the same reason as the secrets screen: a replayed Intent
     * would reopen a form the human already cancelled, and a sheet they cannot get rid of is worse
     * than no sheet.
     */
    private fun consumePrefill(source: Intent?) {
        if (prefillConsumed) return
        if (source?.action != ACTION_ADD_PREFILLED) return
        prefillConsumed = true

        val name = source.getStringExtra(EXTRA_NAME)?.trim().orEmpty()
        val host = source.getStringExtra(EXTRA_HOST).orEmpty()
        val user = source.getStringExtra(EXTRA_USER).orEmpty()
        val port = source.getIntExtra(EXTRA_PORT, 22)
        val description = source.getStringExtra(EXTRA_DESCRIPTION).orEmpty()
        val caller = source.getStringExtra(EXTRA_CALLER)

        source.action = null
        source.removeExtra(EXTRA_NAME)
        source.removeExtra(EXTRA_HOST)
        source.removeExtra(EXTRA_USER)
        source.removeExtra(EXTRA_PORT)
        source.removeExtra(EXTRA_DESCRIPTION)
        source.removeExtra(EXTRA_CALLER)

        if (name.isEmpty()) {
            Debug.log("ssh/add prefill ignored: no name")
            return
        }
        if (!SecretVault.isUnlocked()) {
            // The route checked the DEAD states; this is the ordinary locked case, and the only
            // honest answer is to say so rather than open a sheet that cannot save.
            toast("vault locked — unlock the app, then tap + Add")
            Debug.log("ssh/add prefill refused: vault locked")
            return
        }
        addDialog(
            offeredBy = caller,
            prefill = Prefill(name, host, user, port, description),
        )
    }

    /** What a route offered. No key, no pin — by construction, not by convention. */
    private class Prefill(
        val name: String,
        val host: String,
        val user: String,
        val port: Int,
        val description: String,
    )

    private fun render() {
        val unlocked = SecretVault.isUnlocked()
        header.text = if (unlocked) {
            "Vault unlocked for this session."
        } else {
            "Vault locked — reopen the app and scan your fingerprint."
        }

        listContainer.removeAllViews()
        val names = try {
            SecretVault.ownedBy(this, "ssh")
        } catch (e: Exception) {
            listContainer.addView(row("vault unreadable", e.message ?: "", Theme.DANGER_SURFACE))
            emptyList()
        }
        if (names.isEmpty()) {
            listContainer.addView(row("no connections yet", "tap ADD CONNECTION", Theme.SURFACE))
        }

        for (vaultName in names) {
            val label = vaultName.removePrefix("ssh-")
            val conn = try {
                SshConnection.fromJson(SecretVault.get(this, vaultName))
            } catch (e: Exception) {
                listContainer.addView(
                    row(label, "unreadable: ${e.message}", Theme.DANGER_SURFACE)
                )
                continue
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                com.mido.phonebridge.ui.Theme.padCard(this@SshActivity, this)
                background = Theme.outlined(this@SshActivity, Theme.SURFACE, Theme.RADIUS_CARD)
            }
            card.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = Theme.dp(this@SshActivity, 10) }

            card.addView(Theme.text(this, label, 16f))
            card.addView(
                Theme.text(
                    this, "${conn.user}@${conn.host}:${conn.port}", 13f, Theme.ON_SURFACE_VARIANT
                )
            )
            // **What the box is, above the mechanical facts.** An undescribed connection draws
            // nothing here rather than a placeholder: "no description" is the absence of a fact, and
            // printing the word would be one more line between the human and the address.
            if (conn.description.isNotBlank()) {
                card.addView(
                    Theme.text(
                        this, conn.description.trim(), Theme.TEXT_DETAIL_SP, Theme.ON_SURFACE,
                    ).apply { setPadding(0, Theme.dp(this@SshActivity, 6), 0, 0) }
                )
            }

            // The key type is worth stating: it is the thing a server's authorized_keys cares
            // about, and an unexpected type is a clue something is wrong before a call fails.
            SshKeygen.keyTypeOf(conn.privateKey)?.let {
                card.addView(Theme.text(this, it, Theme.TEXT_CAPTION_SP, Theme.ON_SURFACE_VARIANT))
            }

            // HOST KEY state. A connection with no pin has never been confirmed, and the next call
            // will refuse and report the fingerprint rather than running — saying so here means
            // that refusal is expected rather than surprising.
            val pinned = conn.hostKeyFingerprint
            card.addView(
                Theme.text(
                    this,
                    if (pinned == null) "host key: not yet trusted — the first call will report it"
                    else "host key: $pinned",
                    12f,
                    if (pinned == null) Theme.WARNING else Theme.SUCCESS
                ).apply { setPadding(0, Theme.dp(this@SshActivity, 6), 0, 0) }
            )

            // --- the key's own identity, on the card ---
            //
            // "SSH needs more details when opened" (Mido, 2026-11-04). The card used to name the
            // key type and then offer a button whose only output was a dialog. That meant the two
            // things you actually check against a server — the public key line and its
            // fingerprint — were one tap deep, and the fingerprint was not shown anywhere at all.
            //
            // Both are public by construction: the private half never leaves the vault.
            val pub = SshKeygen.publicKeyOf(conn.privateKey, comment = "phonebridge-$label")
            val fingerprint = pub?.let { SshKeygen.fingerprintOf(it) }
            if (fingerprint != null) {
                card.addView(
                    Theme.text(this, "key fingerprint", Theme.TEXT_CAPTION_SP, Theme.ON_SURFACE_VARIANT)
                        .apply { setPadding(0, Theme.dp(this@SshActivity, 8), 0, 0) }
                )
                card.addView(
                    Theme.text(this, fingerprint, Theme.TEXT_CAPTION_SP, Theme.ON_SURFACE).apply {
                        typeface = Theme.monoFont(this@SshActivity)
                        setTextIsSelectable(true)
                    }
                )
            }
            if (pub != null) {
                card.addView(
                    Theme.text(this, "public key", Theme.TEXT_CAPTION_SP, Theme.ON_SURFACE_VARIANT)
                        .apply { setPadding(0, Theme.dp(this@SshActivity, 8), 0, 0) }
                )
                card.addView(
                    Theme.text(this, pub, Theme.TEXT_CAPTION_SP, Theme.ON_SURFACE).apply {
                        typeface = Theme.monoFont(this@SshActivity)
                        setTextIsSelectable(true)
                    }
                )
            }
            // The vault entry name, so a duplicate label on two hosts is tellable apart.
            card.addView(
                Theme.text(this, "vault entry: $vaultName", Theme.TEXT_CAPTION_SP, Theme.ON_SURFACE_VARIANT)
                    .apply { setPadding(0, Theme.dp(this@SshActivity, 8), 0, 0) }
            )

            val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            // **Fixed order, destructive separated.** Reading actions first, the one edit next, and
            // delete on its own line away from them — the same rule Secrets uses, because a
            // destructive control one key away from a harmless one is where a mis-tap lands.
            buttons.addView(small("copy public key") { copyPublicKey(label, conn) })
            // Editing the description only: the key, host, port and user are a connection's
            // IDENTITY and are pinned against in the vault, so changing them is delete-and-recreate,
            // not an edit. A description that cannot be corrected, though, is worse than none.
            buttons.addView(small("describe") { editDescription(label, vaultName, conn) })
            card.addView(buttons)
            val destructive = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.END
            }
            destructive.addView(small("delete") { confirmDelete(label, vaultName) })
            card.addView(destructive)

            listContainer.addView(card)
        }
    }

    /**
     * Edit only the description of an existing connection.
     *
     * **Nothing else is editable here, deliberately.** Host, port, user and the private key are the
     * connection's identity — the host key is pinned against the address, and the vault entry name is
     * derived from user@host. Letting those change would mean a pin that vouches for one machine
     * carrying over to another. Changing them stays delete-and-recreate.
     */
    private fun editDescription(label: String, vaultName: String, conn: SshConnection) {
        if (!SecretVault.isUnlocked()) {
            toast("vault locked — unlock the app first")
            return
        }
        val errorLine = TextView(this).apply {
            textSize = Theme.TEXT_CAPTION_SP
            setTextColor(Theme.DANGER)
            visibility = android.view.View.GONE
            setPadding(0, Theme.dp(this@SshActivity, 8), 0, 0)
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val field = labelledField(
            box, "DESCRIPTION",
            "What this machine is, and when a caller should use it. Shown on the approval card " +
                "above the command and in GET /help beside the name. It changes nothing about what " +
                "the connection may do. Up to ${SshConnection.MAX_DESCRIPTION} characters.",
            example = "The house NUC. LAN-only jobs: backups, media, local deploys.",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
        ).apply { setText(conn.description) }
        box.addView(errorLine)

        // `refuse` is asked BEFORE the action runs and blocks it when true — that is the seam a
        // validation failure needs, so a too-long description keeps the sheet and the typed text
        // instead of closing on a no-op.
        PaperDialog.show(
            ctx = this,
            title = "Describe $label",
            body = box,
            actions = listOf("save" to {}, "cancel" to {}),
            style = { index -> if (index == 0) Theme.ButtonStyle.PRIMARY else Theme.ButtonStyle.NEUTRAL },
            refuse = { label0 ->
                if (!label0.equals("save", ignoreCase = true)) {
                    false
                } else {
                    val text = field.text.toString().trim()
                    if (text.length > SshConnection.MAX_DESCRIPTION) {
                        errorLine.text = "The description is ${text.length} characters; the limit " +
                            "is ${SshConnection.MAX_DESCRIPTION}."
                        errorLine.visibility = android.view.View.VISIBLE
                        field.requestFocus()
                        true
                    } else {
                        try {
                            val updated = conn.copy(description = text)
                            updated.validate()
                            SecretVault.put(this, vaultName, updated.toJson().toString())
                            Debug.log("ssh: description for '$label' set (${text.length} chars)")
                            render()
                            false
                        } catch (e: Exception) {
                            errorLine.text = "Could not save: ${e.message}"
                            errorLine.visibility = android.view.View.VISIBLE
                            true
                        }
                    }
                }
            },
        )
    }

    /**
     * Show the public key in a selectable box.
     *
     * A DIALOG rather than a clipboard write on the spot: a key silently copied leaves no chance
     * to check it is the one you expect, and this is the one string a human has to carry to a
     * server by hand. The dialog has its own copy button for when that is what you want.
     */
    private fun copyPublicKey(label: String, conn: SshConnection) {
        val pub = SshKeygen.publicKeyOf(conn.privateKey, comment = "phonebridge-$label")
        if (pub == null) {
            toast("could not read the public key for '$label'")
            return
        }
        val box = TextView(this).apply {
            text = pub
            textSize = Theme.TEXT_CAPTION_SP
            typeface = Theme.monoFont(this@SshActivity)
            setTextIsSelectable(true)
            setTextColor(Theme.ON_SURFACE)
            setPadding(
                Theme.dp(this@SshActivity, 12), Theme.dp(this@SshActivity, 10),
                Theme.dp(this@SshActivity, 12), Theme.dp(this@SshActivity, 10)
            )
        }
        PaperDialog.show(
            ctx = this,
            title = "Public key — $label",
            body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(PaperDialog.caption(this@SshActivity, "Add this line to ~/.ssh/authorized_keys on ${conn.host}."))
                addView(
                    box,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = Theme.dp(this@SshActivity, 10) },
                )
            },
            actions = listOf(
                "copy" to {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("ssh public key", pub))
                    toast("public key copied")
                },
                "close" to {},
            ),
            style = { index -> if (index == 0) Theme.ButtonStyle.PRIMARY else Theme.ButtonStyle.NEUTRAL },
        )
    }

    /**
     * Create a connection: generate the key, store it, done.
     *
     * **No key field.** Mido, 2026-10-21: *"generate, or use one if already generated"* — and since
     * there is no way to import one yet, this dialog only generates. The public half is shown
     * immediately afterwards, because a connection with no key installed on the server cannot do
     * anything and the human needs the line right then.
     */
    /**
     * The single way to add a connection: the list's own `+`.
     *
     * Kept as a named entry point rather than an inline lambda so the shape test can assert every
     * credential screen routes ADD through exactly one place.
     */
    private fun addRow() = addDialog()

    private fun addDialog(
        /** The caller that offered this sheet, when it came from `POST /ssh/add`. */
        offeredBy: String? = null,
        prefill: Prefill? = null,
    ) {
        if (!SecretVault.isUnlocked()) {
            toast("vault locked — unlock the app first")
            return
        }
        // The reason a refusal left the form intact, shown inside it, next to the fields.
        val errorLine = TextView(this).apply {
            textSize = Theme.TEXT_CAPTION_SP
            setTextColor(Theme.DANGER)
            visibility = android.view.View.GONE
            setPadding(0, Theme.dp(this@SshActivity, 8), 0, 0)
        }

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // **The sheet says where it came from.** A prefilled form that appears without a source
        // line is indistinguishable from the human's own `+`, and the one fact they need here is
        // that a CALLER filled it in. Neutral ink, because offering a connection is not inherently
        // suspicious — the host and user below are what they must actually read.
        if (prefill != null) {
            box.addView(
                Theme.text(
                    this,
                    (offeredBy?.let { "offered by $it" } ?: "offered by a caller") +
                        " — check the host and user before saving",
                    Theme.TEXT_DETAIL_SP,
                    Theme.ON_SURFACE_VARIANT,
                )
            )
        }

        // **Required first.** Everything here is required except the port, which is prefilled — so
        // the order is the order the connection is described in: what to call it, where it is, as
        // whom, and then the value that is already filled in.
        val nameField = labelledField(
            box, "NAME",
            "What you will call this connection. It becomes part of the route " +
                "(POST /ssh/<name>) and of the policy key, so it is lowercase letters, digits, " +
                "- or _ only. Pick something you will recognise on an approval card.",
            example = "prod",
            required = true,
        ).apply { if (prefill != null) setText(prefill.name) }
        val hostField = labelledField(
            box, "HOST",
            "The address of the machine to connect to — a hostname or an IP. This is what the host " +
                "key is pinned against on the first connection, so a name that resolves differently " +
                "later will be refused rather than trusted quietly.",
            example = "box.example.com",
            required = true,
        ).apply { if (prefill != null) setText(prefill.host) }
        val userField = labelledField(
            box, "USER",
            "The account to log in as. The generated key is installed in THIS user's " +
                "~/.ssh/authorized_keys, so the commands you run are that user's commands.",
            example = "deploy",
            required = true,
        ).apply { if (prefill != null) setText(prefill.user) }
        val portField = labelledField(
            box, "PORT",
            "The SSH port on that machine. Almost always 22; change it only if the server listens " +
                "somewhere else, or if it sits behind a port forward.",
            example = "22",
            inputType = InputType.TYPE_CLASS_NUMBER,
        ).apply { setText((prefill?.port ?: 22).toString()) }
        // **Optional, and last, because it is the only field nobody needs to create a working
        // connection** — but it is the one that decides whether a CALLER picks the right machine.
        // A name is a label; this is what the box is for.
        val descriptionField = labelledField(
            box, "DESCRIPTION (OPTIONAL)",
            "What this machine is, and when a caller should use it. It appears on the approval card " +
                "above the command, and in GET /help beside the connection name, so this is the " +
                "place to say \"the house NUC — use it for anything that must run on the LAN\". " +
                "It never affects what the connection is allowed to do. Up to " +
                "${SshConnection.MAX_DESCRIPTION} characters.",
            example = "The house NUC. LAN-only jobs: backups, media, local deploys.",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
        ).apply { if (prefill != null) setText(prefill.description) }
        box.addView(errorLine)

        // A prefilled name must be VISIBLE, editable and focused — the 0.59.1 lesson from the
        // secrets form: a name delivered as a silent default is a name the human cannot confirm.
        if (prefill != null) nameField.requestFocus()

        // Save, returning "refused?" so the sheet stays open with every field still typed in.
        // Mido, 2026-11-04: *"a failed attempt should keep the dialog and its data for easy fix"*.
        fun attemptCreate(): Boolean {
            val name = nameField.text.toString().trim().lowercase()
            val host = hostField.text.toString().trim()
            val user = userField.text.toString().trim()
            val port = portField.text.toString().trim().toIntOrNull() ?: 22
            val description = descriptionField.text.toString().trim()

            fun refuse(message: String, focus: android.widget.EditText): Boolean {
                errorLine.text = message
                errorLine.visibility = android.view.View.VISIBLE
                focus.requestFocus()
                Debug.log("ssh: add refused: $message")
                return true
            }

            // The rule matches the one the screen uses elsewhere (49 chars here, 48 after the
            // leading character), so a name accepted in one place is accepted everywhere.
            if (description.length > SshConnection.MAX_DESCRIPTION) {
                return refuse(
                    "The description is ${description.length} characters; the limit is " +
                        "${SshConnection.MAX_DESCRIPTION}.",
                    descriptionField,
                )
            }
            if (!name.matches(Regex("[a-z0-9][a-z0-9_-]{0,48}"))) {
                return refuse(
                    "Name must be lowercase letters, digits, - or _ (1-49 chars). " +
                        "\"$name\" has something else.",
                    nameField,
                )
            }
            if (host.isBlank()) return refuse("Host is required.", hostField)
            if (user.isBlank()) return refuse("User is required.", userField)
            if (port !in 1..65535) return refuse("Port must be between 1 and 65535.", portField)
            if (SecretVault.has(this, "ssh-$name")) {
                return refuse("A connection named \"$name\" already exists. Pick another name.", nameField)
            }

            errorLine.visibility = android.view.View.GONE
            try {
                val key = SshKeygen.generate(comment = "phonebridge-$name")
                val conn = SshConnection(
                    host = host,
                    port = port,
                    user = user,
                    privateKey = key.privateKey,
                    // Nothing pinned yet: the first call reports the fingerprint and refuses, which
                    // is the confirmation step.
                    hostKeyFingerprint = null,
                    description = description,
                )
                SecretVault.put(
                    this, "ssh-$name", conn.toJson().toString(),
                    kind = SecretVault.SecretMeta.Kind.SSH,
                    // Declared ownership: the SSH screen lists `ownedBy("ssh")` rather than
                    // pattern-matching the `ssh-` prefix, which is what let this name convention
                    // leak into other screens.
                    owner = "ssh",
                )
                render()
                // Show the public key straight away — the connection is useless until the human
                // installs it, so handing it over now is the only useful next step. Posted, so it
                // opens after this sheet closes rather than behind it.
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    copyPublicKey(name, conn)
                }
                return false
            } catch (e: PluginError) {
                // Logged as well as shown: this is the one path whose failure the human reports as
                // "it just doesn't work".
                Debug.log("ssh: create '$name' failed: ${e.code}: ${e.message}")
                return refuse("${e.code}: ${e.message}", nameField)
            } catch (t: Throwable) {
                // **Throwable, not Exception.** The 0.40.3 failure was a `NoClassDefFoundError` from
                // inside JSch — an `Error`, which an `Exception` catch does not see at all. Correct
                // here precisely because this is a UI boundary: the process must not die and the
                // reason must reach the log.
                Debug.log("ssh: create '$name' CRASHED: ${t.javaClass.name}: ${t.message}")
                return refuse("Could not create key: ${t.javaClass.simpleName}: ${t.message}", nameField)
            }
        }

        PaperDialog.show(
            ctx = this,
            title = "Add SSH connection",
            body = box,
            actions = listOf("generate key" to {}, "cancel" to {}),
            style = { index -> if (index == 0) Theme.ButtonStyle.PRIMARY else Theme.ButtonStyle.NEUTRAL },
            refuse = { label -> if (label == "generate key") attemptCreate() else false },
        )
    }

    private fun confirmDelete(label: String, vaultName: String) {
        AlertDialog.Builder(this)
            .setTitle("Delete '$label'?")
            .setMessage(
                "This removes the connection and its private key from the vault. The public key " +
                    "stays in authorized_keys on the server — remove that line there too if you " +
                    "want to revoke it."
            )
            .setPositiveButton("delete") { _, _ ->
                try {
                    SecretVault.delete(this, vaultName)
                    render()
                    toast("deleted '$label'")
                } catch (e: Exception) {
                    toast("could not delete: ${e.message}")
                }
            }
            .setNegativeButton("cancel", null)
            .showDestructive()
    }

    private fun row(title: String, detail: String, color: Int) = TextView(this).apply {
        text = "$title\n$detail"
        textSize = Theme.TEXT_BODY_SP
        setTextColor(Theme.ON_SURFACE)
        com.mido.phonebridge.ui.Theme.padCard(this@SshActivity, this)
        background = com.mido.phonebridge.ui.Theme.card(this@SshActivity, color)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = Theme.dp(this@SshActivity, 10) }
    }

    private fun small(label: String, onClick: () -> Unit) =
        Theme.button(this, label, Theme.ButtonStyle.NEUTRAL, small = true, onClick = onClick)

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }
}
